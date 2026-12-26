//! Removing objects: the app runs the model, the engine gives it the pictures and keeps the result
//! ([`lightcraft_engine::removal`]).

use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use lightcraft_engine::catalog::PhotoId;
use lightcraft_engine::memory;
use lightcraft_engine::removal::{Removal, Selection};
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
        let start = self.lock().start_removal(PhotoId(id), chosen, attempt as usize, replaces.map(|i| i as usize))?;
        Ok(RemovalJob::of(start.start().map_err(MobileError::Render)?))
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
        Ok(self.lock().keep_refined(PhotoId(id), vec![(patch, made.patch)])?)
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
    use lightcraft_engine::pipeline::removal::{Patch, id_of};
    id_of(&bytes) == id && Patch::decode(&bytes).is_some()
}
