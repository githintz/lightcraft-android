//! Removing objects: the app runs the model, the engine gives it the pictures and keeps the result
//! ([`lightcraft_engine::removal`]).

use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use lightcraft_engine::catalog::PhotoId;
use lightcraft_engine::memory;
use lightcraft_engine::removal::found::{Area, Picture};
use lightcraft_engine::removal::people::{self, Found, Outline, Stays, View};
use lightcraft_engine::removal::{Fill, Removal, Selection, lines};
use lightcraft_geom::Point;

use crate::{MobileError, MobileSession};

/// A picture of 512 × 512 for the model: planes of red, green and blue from 0 to 1, and one that is 1
/// where it has to draw. Both as little-endian 32-bit floats.
#[derive(Debug, Clone, uniffi::Record)]
pub struct RemovalStep {
    pub rgb: Vec<u8>,
    pub hole: Vec<u8>,
}

/// Something being removed from a photo.
#[derive(uniffi::Object)]
pub struct RemovalJob {
    removal: Mutex<Option<Removal>>,
}

/// What a model outlined in a part of the photo: `rect` (left, top, right, bottom, 0 to 1 of the
/// photo) as `width` × `height` values from 0 to 255. `label`: which kind of thing (0: a person).
#[derive(Debug, Clone, uniffi::Record)]
pub struct SeenOutline {
    pub label: u32,
    pub score: f32,
    pub rect: Vec<f64>,
    pub width: u32,
    pub height: u32,
    pub data: Vec<u8>,
}

/// A part of the photo (`rect`, 0 to 1) a model looked at, and what it saw there.
#[derive(Debug, Clone, uniffi::Record)]
pub struct SeenView {
    pub rect: Vec<f64>,
    pub outlines: Vec<SeenOutline>,
}

/// Why something found isn't chosen from the start.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum FoundStays {
    /// It looks like the photo's subject.
    Subject,
    /// Somebody in a car.
    Vehicle,
    /// A line in front of something other than the sky.
    Covering,
}

/// Something found on a photo as the editor shows it without its crop: `width` × `height` places
/// from `x`, `y` on, each 0 or 255.
#[derive(Debug, Clone, uniffi::Record)]
pub struct FoundThing {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
    pub on: Vec<u8>,
    pub stays: Option<FoundStays>,
    /// In front of the sky only: no model is needed to take it out.
    pub sky: bool,
}

impl FoundThing {
    fn of(f: Found) -> FoundThing {
        let stays = f.stays.map(|s| match s {
            Stays::Subject => FoundStays::Subject,
            Stays::Vehicle => FoundStays::Vehicle,
            Stays::Covering => FoundStays::Covering,
        });
        let n = |v: usize| u32::try_from(v).unwrap_or(u32::MAX);
        let on = f.area.on.iter().map(|on| if *on { 255 } else { 0 }).collect();
        FoundThing { x: n(f.area.x), y: n(f.area.y), width: n(f.area.width), height: n(f.area.height), on, stays, sky: f.fill == Fill::Sky }
    }

    /// Back, on a photo of `whole` places; `None` when it isn't on it.
    fn found(self, whole: (usize, usize)) -> Option<Found> {
        let (x, y, width, height) = (self.x as usize, self.y as usize, self.width as usize, self.height as usize);
        let fits = x.checked_add(width)? <= whole.0 && y.checked_add(height)? <= whole.1 && width.checked_mul(height)? == self.on.len();
        let area = Area { whole, x, y, width, height, on: self.on.into_iter().map(|v| v >= 128).collect() };
        fits.then_some(Found { area, stays: None, fill: if self.sky { Fill::Sky } else { Fill::Model } })
    }
}

fn picture(width: u32, height: u32, rgba: &[u8]) -> Result<Picture<'_>, MobileError> {
    Picture::new(width as usize, height as usize, rgba).ok_or_else(|| MobileError::Command("the picture has another size".into()))
}

/// What a model saw, as the engine takes it; what makes no sense is left out.
pub(crate) fn views(views: Vec<SeenView>) -> Vec<View> {
    let rect = |r: &[f64]| <[f64; 4]>::try_from(r).ok().filter(|r| r.iter().all(|v| v.is_finite()) && r[2] > r[0] && r[3] > r[1]);
    views
        .into_iter()
        .filter_map(|v| {
            let one = |o: SeenOutline| Some(Outline { label: o.label, score: o.score, rect: rect(&o.rect)?, width: o.width as usize, height: o.height as usize, data: o.data });
            Some(View { rect: rect(&v.rect)?, outlines: v.outlines.into_iter().filter_map(one).collect() })
        })
        .collect()
}

fn floats(v: &[f32]) -> Vec<u8> {
    v.iter().flat_map(|v| v.to_le_bytes()).collect()
}

fn selection(chosen: Vec<u8>, width: u32, height: u32) -> Result<Selection, MobileError> {
    Selection::new(width as usize, height as usize, chosen).ok_or_else(|| MobileError::Command("the selection has another size".into()))
}

impl RemovalJob {
    fn of(removal: Removal) -> Arc<Self> {
        Arc::new(RemovalJob { removal: Mutex::new(Some(removal)) })
    }

    fn lock(&self) -> MutexGuard<'_, Option<Removal>> {
        self.removal.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn made(&self) -> Result<Vec<lightcraft_engine::removal::Made>, MobileError> {
        Ok(self.lock().take().ok_or_else(|| MobileError::Command("this removal is over".into()))?.made())
    }
}

#[uniffi::export]
impl RemovalJob {
    /// The next picture for the model; `None` when everything is drawn. Blocks.
    pub fn next(&self) -> Option<RemovalStep> {
        let step = self.lock().as_mut()?.next_step()?;
        Some(RemovalStep { rgb: floats(&step.rgb), hole: floats(&step.hole) })
    }

    /// What the model drew for the last [`Self::next`], as its `rgb`. Blocks.
    pub fn answer(&self, rgb: Vec<u8>) -> Result<(), MobileError> {
        let v: Vec<f32> = rgb.as_chunks::<4>().0.iter().map(|b| f32::from_le_bytes(*b)).collect();
        match self.lock().as_mut() {
            Some(r) => r.answer(&v).map_err(MobileError::Render),
            None => Err(MobileError::Command("this removal is over".into())),
        }
    }

    /// How many of its things are done, and how many there are.
    pub fn count(&self) -> Vec<u32> {
        let (done, all) = self.lock().as_ref().map_or((0, 0), Removal::count);
        [done, all].into_iter().filter_map(|n| u32::try_from(n).ok()).collect()
    }

    /// How far it is, 0 to 1.
    pub fn progress(&self) -> f64 {
        self.lock().as_ref().map_or(1.0, Removal::progress)
    }
}

#[uniffi::export]
impl MobileSession {
    /// The point of photo `id` its AI selections know (without lens corrections, 0–1) for one of the
    /// photo as the editor shows it (0–1, as spots have).
    pub fn removal_point(&self, id: u64, x: f64, y: f64) -> Vec<f64> {
        self.lock().removal_point(PhotoId(id), Point::new(x, y)).map(|p| vec![p.x, p.y]).unwrap_or_default()
    }

    /// What a model found on photo `id` (`found`: 0 or 255 for each of `found_width` × `found_height`
    /// places, from [`Self::render_segment_input`]'s picture) as the editor shows the photo, a little
    /// wider than the model's outline, on `width` × `height` places. Blocks.
    pub fn removal_selection(&self, id: u64, found: Vec<u8>, found_width: u32, found_height: u32, width: u32, height: u32) -> Result<Vec<u8>, MobileError> {
        let found = selection(found, found_width, found_height)?;
        let s = self.lock().removal_selection(PhotoId(id), &found, width.max(1) as usize, height.max(1) as usize);
        s.map(|s| s.data).ok_or(MobileError::NoPhoto(id))
    }

    /// Start to remove `chosen` (0 or 255 for each of `width` × `height` places of the photo as the
    /// editor shows it, without its crop) from photo `id`. `attempt` counts up for another answer;
    /// `replaces`: it is another answer for that spot. Reads the photo: blocks.
    pub fn removal_begin(&self, id: u64, chosen: Vec<u8>, width: u32, height: u32, attempt: u32, replaces: Option<u32>) -> Result<Arc<RemovalJob>, MobileError> {
        let chosen = selection(chosen, width, height)?;
        let start = self.lock().start_removal(PhotoId(id), &chosen, attempt as usize, replaces.map(|i| i as usize))?;
        Ok(RemovalJob::of(start.start().map_err(MobileError::Render)?))
    }

    /// Who is on photo `id`: `views` is what a model saw on the picture `rgba`
    /// ([`Self::render_segment_input`]). As the editor shows the photo, on `width` × `height` places. Blocks.
    #[allow(clippy::too_many_arguments)]
    pub fn find_people(&self, id: u64, rgba: Vec<u8>, picture_width: u32, picture_height: u32, views: Vec<SeenView>, width: u32, height: u32) -> Result<Vec<FoundThing>, MobileError> {
        let p = picture(picture_width, picture_height, &rgba)?;
        let views = self::views(views);
        let frame = self.lock().removal_frame(PhotoId(id)).ok_or(MobileError::NoPhoto(id))?;
        let found = people::shown(people::people(&p, &views), &frame, width.max(1) as usize, height.max(1) as usize);
        Ok(found.into_iter().map(FoundThing::of).collect())
    }

    /// The power lines on photo `id`: `sky` is how sure a model is that there is sky, on `side` × `side`
    /// places over the picture `rgba` (little-endian 32-bit floats, above 0: it is), and `ground` what is there
    /// otherwise, a byte for each: 0 houses, 1 mountains and trees, 2 fields and grass, 3 water, people and
    /// vehicles; empty, only the sky is searched. As [`Self::find_people`]. Blocks.
    #[allow(clippy::too_many_arguments)]
    pub fn find_lines(&self, id: u64, rgba: Vec<u8>, picture_width: u32, picture_height: u32, sky: Vec<u8>, ground: Vec<u8>, side: u32, width: u32, height: u32) -> Result<Vec<FoundThing>, MobileError> {
        let p = picture(picture_width, picture_height, &rgba)?;
        let sky: Vec<f32> = sky.as_chunks::<4>().0.iter().map(|b| f32::from_le_bytes(*b)).collect();
        let frame = self.lock().removal_frame(PhotoId(id)).ok_or(MobileError::NoPhoto(id))?;
        let ground: Vec<lines::Ground> = ground.into_iter().map(lines::Ground::of).collect();
        let found = lines::shown(lines::lines(&p, &sky, &ground, side as usize), &frame, width.max(1) as usize, height.max(1) as usize);
        Ok(found.into_iter().map(FoundThing::of).collect())
    }

    /// Start to remove what is `chosen` ([`Self::removal_begin`]) of the things that were `found` on
    /// photo `id`, and what else is chosen, each by itself. Blocks.
    pub fn removal_begin_found(&self, id: u64, found: Vec<FoundThing>, chosen: Vec<u8>, width: u32, height: u32) -> Result<Arc<RemovalJob>, MobileError> {
        let chosen = selection(chosen, width, height)?;
        let found: Vec<Found> = found.into_iter().filter_map(|f| f.found((chosen.width, chosen.height))).collect();
        let start = self.lock().start_removing_found(PhotoId(id), &found, &chosen)?;
        Ok(RemovalJob::of(start.start().map_err(MobileError::Render)?))
    }

    /// Whether spot `index` of photo `id` holds what the model drew (what was carried across the sky needs none).
    pub fn removal_by_model(&self, id: u64, index: u32) -> bool {
        self.lock().removed_by_model(PhotoId(id), index as usize)
    }

    /// Put what `job` removed into photo `id`'s edit, as one step: the places of its spots.
    pub fn removal_keep(&self, id: u64, job: &RemovalJob, replaces: Option<u32>) -> Result<Vec<u32>, MobileError> {
        let made = job.made()?;
        let at = self.lock().keep_removed(PhotoId(id), made, replaces.map(|i| i as usize))?;
        Ok(at.into_iter().filter_map(|i| u32::try_from(i).ok()).collect())
    }

    /// Spot `index` of photo `id` as JSON, for [`Self::removal_use`].
    pub fn removal_result(&self, id: u64, index: u32) -> Option<String> {
        let d = self.lock().develop_of(PhotoId(id))?;
        serde_json::to_string(d.spots.get(index as usize)?).ok()
    }

    /// Show another answer for spot `index` of photo `id`: one of [`Self::removal_result`].
    pub fn removal_use(&self, id: u64, index: u32, result: String) -> Result<(), MobileError> {
        let spot = serde_json::from_str(&result).map_err(|e| MobileError::Command(format!("result: {e}")))?;
        Ok(self.lock().use_removed(PhotoId(id), index as usize, spot)?)
    }

    /// Which attempt ([`Self::removal_begin`]) spot `index` of photo `id` shows.
    pub fn removal_attempt(&self, id: u64, index: u32) -> Option<u32> {
        u32::try_from(self.lock().removal_attempt(PhotoId(id), index as usize)?).ok()
    }

    /// Where spot `index` of photo `id` removed something, on `width` × `height` places of the photo as the editor shows it.
    pub fn removal_area(&self, id: u64, index: u32, width: u32, height: u32) -> Option<Vec<u8>> {
        self.lock().removed_area(PhotoId(id), index as usize, width.max(1) as usize, height.max(1) as usize).map(|s| s.data)
    }

    /// The spots of photo `id` that were removed on its preview, and would be sharper from the original that is here now.
    pub fn removal_coarse(&self, id: u64) -> Vec<u32> {
        self.lock().coarse_removals(PhotoId(id)).into_iter().filter_map(|i| u32::try_from(i).ok()).collect()
    }

    /// Start to remove what spot `index` of photo `id` removed again, the same way, on the original. Blocks.
    pub fn removal_again(&self, id: u64, index: u32) -> Result<Arc<RemovalJob>, MobileError> {
        let start = self.lock().start_removal_again(PhotoId(id), index as usize)?;
        Ok(RemovalJob::of(memory::in_background(|| start.start()).map_err(MobileError::Render)?))
    }

    /// Put what `job` made ([`Self::removal_again`]) in the place of `patch`; not an undo step. Whether
    /// the photo still had it.
    pub fn removal_replace(&self, id: u64, patch: String, job: &RemovalJob) -> Result<bool, MobileError> {
        let Some(made) = job.made()?.into_iter().next() else { return Ok(false) };
        Ok(self.lock().keep_refined(PhotoId(id), vec![(patch, made.patches)])?)
    }

    /// Give what was removed on photo `id`'s preview the fine detail of its original, without the
    /// model. Not an undo step. Whether anything changed. Blocks.
    pub fn removal_refine(&self, id: u64) -> Result<bool, MobileError> {
        let Some(start) = self.lock().start_refine(PhotoId(id)) else { return Ok(false) };
        let better = memory::in_background(|| start.run()).map_err(MobileError::Render)?;
        Ok(self.lock().keep_refined(PhotoId(id), better)?)
    }

    /// The folder this library keeps the pixels of removed objects in.
    pub fn removals_dir(&self) -> Option<String> {
        Some(self.lock().removals_dir()?.to_string_lossy().into_owned())
    }

    /// Delete kept pixels no photo has needed for `days`: how many.
    pub fn removal_clean(&self, days: u32) -> u32 {
        let n = self.lock().clean_removals(std::time::Duration::from_secs(u64::from(days) * 86_400));
        u32::try_from(n).unwrap_or(u32::MAX)
    }
}

/// The kept pixels an edit's settings (as an edit record carries them) need, by id: each a file
/// `<id>.lcpatch`.
#[uniffi::export]
pub fn removal_files(develop: String) -> Vec<String> {
    serde_json::from_str(&develop).map(|d| lightcraft_engine::removal::needed(&d)).unwrap_or_default()
}

/// Whether `bytes` are the kept pixels called `id`, whole.
#[uniffi::export]
pub fn removal_file_ok(id: String, bytes: Vec<u8>) -> bool {
    use lightcraft_engine::pipeline::removal::{decode, id_of};
    id_of(&bytes) == id && decode(&bytes).is_some()
}
