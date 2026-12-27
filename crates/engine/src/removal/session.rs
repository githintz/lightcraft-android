//! Removing objects from a photo of an open library.

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use lightcraft_catalog::{Op, PhotoId, Source};
use lightcraft_develop::DevelopSettings;
use lightcraft_pipeline::geometry::Frame;
use lightcraft_pipeline::removal as kept;

use super::found::apart;
use super::people::Found;
use super::sky::BLENDED;
use super::{Fill, Made, Removal, Selection, Thing, area_of, dir, needed, refined, selected, things};
use crate::media::{SourceLevel, SourceRef};
use crate::{EngineError, Result, Session};

/// Long edge of the area a removal is done again on.
const AREA_EDGE: f64 = 2048.0;

/// Whether a source `long` pixels along its long edge would give `p` more detail.
fn is_coarse(p: &kept::Patch, long: usize) -> bool {
    long.min(p.limit) as f64 >= p.made_on as f64 * 1.25
}

fn said(s: impl Into<String>) -> EngineError {
    EngineError::Other(s.into())
}

/// A removal whose photo still has to be read ([`Self::start`], away from the session).
pub struct RemovalStart {
    source: SourceRef,
    settings: DevelopSettings,
    frame: Frame,
    things: Vec<Thing>,
    attempt: usize,
}

impl RemovalStart {
    pub fn start(self) -> std::result::Result<Removal, String> {
        let src = self.source.load_source()?.image;
        Removal::each(&src, &self.settings, &self.frame, self.things, self.attempt)
    }
}

/// Removed objects made on a photo's preview, to be drawn again with the original's detail ([`Self::run`]).
pub struct RefineStart {
    source: SourceRef,
    patches: Vec<(String, kept::Pieces)>,
}

impl RefineStart {
    /// The sharper pixels, each with the id of those they replace.
    pub fn run(self) -> std::result::Result<Vec<(String, Vec<kept::Patch>)>, String> {
        let src = self.source.load_source()?.image;
        let better = |pieces: kept::Pieces| {
            let new: Vec<Option<kept::Patch>> = pieces.iter().map(|p| refined(p, &src)).collect();
            new.iter().any(Option::is_some).then(|| new.into_iter().zip(pieces.iter()).map(|(n, p)| n.unwrap_or_else(|| (**p).clone())).collect())
        };
        Ok(self.patches.into_iter().filter_map(|(id, p)| Some((id, better(p)?))).collect())
    }
}

impl Session {
    /// Where this library keeps the pixels of removed objects (none: a library in memory).
    pub fn removals_dir(&self) -> Option<PathBuf> {
        self.library.as_ref().map(|l| dir(&l.dir))
    }

    /// Remove what `chosen` holds from photo `id`; `replaces`: another answer for that spot of its edit.
    pub fn start_removal(&mut self, id: PhotoId, chosen: &Selection, attempt: usize, replaces: Option<usize>) -> Result<RemovalStart> {
        self.start_removals(id, things(chosen).into_iter().map(|chosen| Thing { chosen, fill: Fill::Model }).collect(), attempt, replaces)
    }

    /// Remove what is `chosen` of what was `found` on photo `id`, and what else is chosen, each by itself.
    pub fn start_removing_found(&mut self, id: PhotoId, found: &[Found], chosen: &Selection) -> Result<RemovalStart> {
        self.start_removals(id, apart(found, chosen), 0, None)
    }

    fn start_removals(&mut self, id: PhotoId, things: Vec<Thing>, attempt: usize, replaces: Option<usize>) -> Result<RemovalStart> {
        let photo = self.catalog.photo(id).ok_or_else(|| said("no such photo"))?.clone();
        let d = self.develop_of(id).unwrap_or_default();
        let frame = self.mask_frame(id, &d).ok_or_else(|| said("no such photo"))?;
        let mut settings = (*d).clone();
        if let Some(i) = replaces.filter(|i| *i < settings.spots.len()) {
            settings.spots.remove(i);
        }
        Ok(RemovalStart { source: self.media.source_ref(&photo, SourceLevel::Full), settings, frame, things, attempt })
    }

    /// Which attempt spot `index` of photo `id` shows ([`Self::start_removal`]; [`BLENDED`]: no model's); none when it holds no kept pixels.
    pub fn removal_attempt(&self, id: PhotoId, index: usize) -> Option<usize> {
        Some(kept::get(self.develop_of(id)?.spots.get(index)?.patch.as_deref()?)?.first()?.attempt)
    }

    /// Which spots of photo `id` hold something removed on a preview that its original, which is here now, would do better.
    pub fn coarse_removals(&self, id: PhotoId) -> Vec<usize> {
        let (Some(photo), Some(d)) = (self.catalog.photo(id), self.develop_of(id)) else { return Vec::new() };
        let there = matches!(&photo.source, Source::File { path } if std::path::Path::new(path).is_file());
        let long = photo.width.max(photo.height) as usize;
        let coarse = |s: &lightcraft_develop::Spot| s.patch.as_deref().and_then(kept::get).is_some_and(|p| p.iter().any(|p| is_coarse(p, long)));
        d.spots.iter().enumerate().filter(|(_, s)| there && coarse(s)).map(|(i, _)| i).collect()
    }

    /// Remove what spot `index` of photo `id` removed again, the same way, on the source there is now.
    pub fn start_removal_again(&mut self, id: PhotoId, index: usize) -> Result<RemovalStart> {
        let d = self.develop_of(id).ok_or_else(|| said("no such photo"))?;
        let patches = d.spots.get(index).and_then(|s| kept::get(s.patch.as_deref()?)).ok_or_else(|| said("nothing was removed there"))?;
        let frame = self.mask_frame(id, &d).ok_or_else(|| said("no such photo"))?;
        let (w, h) = (frame.ow, frame.oh);
        let k = AREA_EDGE / w.max(h).max(1.0);
        let chosen = area_of(&frame, &patches, ((w * k).round() as usize).max(1), ((h * k).round() as usize).max(1));
        let attempt = patches.first().map_or(0, |p| p.attempt);
        let fill = if attempt == BLENDED { Fill::Sky } else { Fill::Model };
        self.start_removals(id, vec![Thing { chosen, fill }], attempt, Some(index))
    }

    /// Put what was removed into photo `id`'s edit, as one step; which spots they are.
    /// `replaces`: the first takes the place of that spot.
    pub fn keep_removed(&mut self, id: PhotoId, made: Vec<Made>, replaces: Option<usize>) -> Result<Vec<usize>> {
        let dir = self.removals_dir().ok_or_else(|| said("removing objects needs a library on disk"))?;
        if made.is_empty() {
            return Err(said("nothing was removed"));
        }
        let mut d = (*self.develop_of(id).ok_or_else(|| said("no such photo"))?).clone();
        let mut at = Vec::new();
        for m in made {
            let mut spot = m.spot;
            spot.patch = Some(kept::store(&dir, &m.patches).map_err(|e| said(format!("couldn't keep the result: {e}")))?);
            match replaces.filter(|i| at.is_empty() && *i < d.spots.len()) {
                Some(i) => {
                    d.spots[i] = spot;
                    at.push(i);
                }
                None => {
                    at.push(d.spots.len());
                    d.spots.push(spot);
                }
            }
        }
        self.set_develop(id, d, "Remove Object")?;
        self.active_spot = at.last().copied();
        Ok(at)
    }

    /// Show another answer for spot `index` of photo `id`: one of those made for it before, as they
    /// were kept (`patch`, and the spot's own points as JSON `Spot`).
    pub fn use_removed(&mut self, id: PhotoId, index: usize, spot: lightcraft_develop::Spot) -> Result<()> {
        let mut d = (*self.develop_of(id).ok_or_else(|| said("no such photo"))?).clone();
        let at = d.spots.get_mut(index).ok_or_else(|| said("no such spot"))?;
        *at = spot;
        self.set_develop(id, d, "Remove Object")
    }

    /// The point of the photo without lens corrections (what the model reads) for one of the photo as the editor shows it.
    pub fn removal_point(&self, id: PhotoId, p: lightcraft_geom::Point) -> Option<lightcraft_geom::Point> {
        let d = self.develop_of(id)?;
        Some(self.mask_frame(id, &d)?.for_mask(true).norm_to_mask(p))
    }

    /// What the model found on the photo without lens corrections (`found`), as the editor shows the photo.
    pub fn removal_selection(&self, id: PhotoId, found: &Selection, width: usize, height: usize) -> Option<Selection> {
        let d = self.develop_of(id)?;
        Some(selected(&self.mask_frame(id, &d)?, found, width, height))
    }

    /// Where spot `index` of photo `id` removed something, as the editor shows the photo.
    pub fn removed_area(&self, id: PhotoId, index: usize, width: usize, height: usize) -> Option<Selection> {
        let d = self.develop_of(id)?;
        let patches = kept::get(d.spots.get(index)?.patch.as_deref()?)?;
        Some(area_of(&self.mask_frame(id, &d)?, &patches, width, height))
    }

    /// The shape of photo `id` as the editor shows it without its crop, for what is found on it
    /// ([`people::shown`](super::people::shown), [`lines::shown`](super::lines::shown)).
    pub fn removal_frame(&self, id: PhotoId) -> Option<Frame> {
        let d = self.develop_of(id)?;
        Some(self.mask_frame(id, &d)?.for_mask(true).into_owned())
    }

    /// The shape of photo `id` as the editor shows it, cropped.
    pub fn view_frame(&self, id: PhotoId) -> Option<Frame> {
        let (d, p) = (self.develop_of(id)?, self.catalog.photo(id)?);
        let f = Frame::with_lens(p.width.max(1) as usize, p.height.max(1) as usize, &d.effective(), true, p.embedded_lens.as_deref());
        Some(f.for_mask(true).into_owned())
    }

    /// Whether spot `index` of photo `id` holds what a model drew (and not the sky carried across).
    pub fn removed_by_model(&self, id: PhotoId, index: usize) -> bool {
        self.removal_attempt(id, index).is_some_and(|a| a != BLENDED)
    }

    /// The removed objects of photo `id` that its original would make sharper; none when the
    /// original isn't there, or they have its detail already.
    pub fn start_refine(&mut self, id: PhotoId) -> Option<RefineStart> {
        let photo = self.catalog.photo(id)?.clone();
        let Source::File { path } = &photo.source else { return None };
        if !std::path::Path::new(path).is_file() {
            return None;
        }
        let d = self.develop_of(id)?;
        let long = photo.width.max(photo.height) as usize;
        let patches: Vec<_> = needed(&d)
            .into_iter()
            .filter_map(|id| kept::get(&id).map(|p| (id, p)))
            .filter(|(_, p)| p.iter().any(|p| is_coarse(p, long)))
            .collect();
        (!patches.is_empty()).then(|| RefineStart { source: self.media.source_ref(&photo, SourceLevel::Full), patches })
    }

    /// Put sharper pixels ([`RefineStart::run`]) in the place of those they were made from: housekeeping,
    /// not a step of the user's. Whether anything changed.
    pub fn keep_refined(&mut self, id: PhotoId, better: Vec<(String, Vec<kept::Patch>)>) -> Result<bool> {
        let Some(dir) = self.removals_dir() else { return Ok(false) };
        let photo = self.catalog.photo(id).ok_or_else(|| said("no such photo"))?;
        let (mut d, edited) = ((*photo.develop).clone(), photo.edited.clone());
        let mut changed = false;
        for (old, patches) in better {
            let new = kept::store(&dir, &patches).map_err(|e| said(e.to_string()))?;
            for s in d.spots.iter_mut().filter(|s| s.patch.as_ref() == Some(&old)) {
                s.patch = Some(new.clone());
                changed = true;
            }
        }
        if changed {
            self.apply_unrecorded(Op::SetDevelop { id, settings: Arc::new(d), label: "Remove Object".into(), edited })?;
        }
        Ok(changed)
    }

    /// Delete kept pixels no edit has needed for `age`: those of removals undone, or done again.
    pub fn clean_removals(&self, age: Duration) -> usize {
        let Some(dir) = self.removals_dir() else { return 0 };
        let old: Vec<_> = std::fs::read_dir(&dir)
            .into_iter()
            .flatten()
            .flatten()
            .filter(|f| f.metadata().and_then(|m| m.modified()).ok().and_then(|m| m.elapsed().ok()).is_some_and(|e| e > age))
            .filter_map(|f| f.path().file_stem()?.to_str().filter(|id| kept::is_id(id)).map(|id| (id.to_string(), f.path())))
            .collect();
        if old.is_empty() {
            return 0;
        }
        let mut used = std::collections::HashSet::new();
        for p in self.catalog.photos() {
            let all = std::iter::once(&p.develop).chain(p.versions.iter().map(|v| &v.settings)).chain(p.history.iter().map(|h| &h.settings));
            for d in all.filter(|d| !d.spots.is_empty()) {
                used.extend(needed(d));
            }
        }
        old.into_iter().filter(|(id, path)| !used.contains(id) && std::fs::remove_file(path).is_ok()).count()
    }
}
