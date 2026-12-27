//! Masks for parts of a person: the app runs the models, the engine says at what they look and what
//! their answers mean ([`lightcraft_engine::parts`]).

use std::sync::{Arc, Mutex, MutexGuard, PoisonError};

use lightcraft_engine::catalog::PhotoId;
use lightcraft_engine::parts::{self, Finder, Model, Part, Who};

use crate::removal::{SeenView, views};
use crate::{MobileError, MobileSession};

/// The models that look at a person.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PartsModel {
    Pose,
    Face,
    Points,
    Regions,
}

/// What `model` is to look at next: its input of `shape`, as little-endian 32-bit floats.
#[derive(Debug, Clone, uniffi::Record)]
pub struct PartsStep {
    pub model: PartsModel,
    pub shape: Vec<i64>,
    pub input: Vec<u8>,
}

/// Somebody on the photo: `rect` (left, top, right, bottom, 0 to 1 of it), and the names of what
/// can be selected of them ("face skin").
#[derive(Debug, Clone, uniffi::Record)]
pub struct PartsPerson {
    pub rect: Vec<f64>,
    pub parts: Vec<String>,
    /// The largest one.
    pub main: bool,
}

/// Looking for the parts of everybody on a photo: [`Self::next`] and [`Self::answer`] until there is
/// nothing more to look at.
#[derive(uniffi::Object)]
pub struct PartsFinder {
    finder: Mutex<Finder>,
}

fn whose(person: i32) -> Who {
    match usize::try_from(person) {
        Ok(0) => Who::Everyone,
        Ok(n) => Who::One(n),
        Err(_) => Who::Main,
    }
}

fn part(name: &str) -> Result<Part, MobileError> {
    Part::of(name).map(|p| p.0).ok_or_else(|| MobileError::Command(format!("`{name}` is no part of a person")))
}

impl PartsFinder {
    fn lock(&self) -> MutexGuard<'_, Finder> {
        self.finder.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

/// On `rgba` ([`MobileSession::render_segment_input`]), where `views` is what a model outlined on all of it.
#[uniffi::export]
pub fn parts_begin(rgba: Vec<u8>, width: u32, height: u32, views: Vec<SeenView>) -> Result<Arc<PartsFinder>, MobileError> {
    let finder = Finder::new(width as usize, height as usize, rgba, &self::views(views)).ok_or_else(|| MobileError::Render("the picture is damaged".into()))?;
    Ok(Arc::new(PartsFinder { finder: Mutex::new(finder) }))
}

/// Whether `kind` ([`crate::PresetInfo::selects`]) is a part of a person.
#[uniffi::export]
pub fn parts_has(kind: String) -> bool {
    Part::of(&kind).is_some()
}

/// Long edge of the picture parts are looked for on.
#[uniffi::export]
pub fn parts_edge() -> u32 {
    parts::EDGE as u32
}

#[uniffi::export]
impl PartsFinder {
    /// `None`: everybody has been looked at.
    pub fn next(&self) -> Option<PartsStep> {
        let s = self.lock().next()?;
        let model = match s.model {
            Model::Pose => PartsModel::Pose,
            Model::Face => PartsModel::Face,
            Model::Points => PartsModel::Points,
            Model::Regions => PartsModel::Regions,
        };
        Some(PartsStep { model, shape: s.shape.iter().map(|n| *n as i64).collect(), input: s.input.iter().flat_map(|v| v.to_le_bytes()).collect() })
    }

    /// The model's answers, in its own order (little-endian 32-bit floats). Blocks.
    pub fn answer(&self, outputs: Vec<Vec<u8>>) -> Result<(), MobileError> {
        let outputs: Vec<Vec<f32>> = outputs.iter().map(|o| o.as_chunks::<4>().0.iter().map(|b| f32::from_le_bytes(*b)).collect()).collect();
        self.lock().answer(&outputs).map_err(MobileError::Render)
    }

    /// How far it is: 0 to 1.
    pub fn progress(&self) -> f64 {
        self.lock().progress()
    }

    /// Who is on the photo, from the left.
    pub fn people(&self) -> Vec<PartsPerson> {
        self.lock().people().into_iter().map(|p| PartsPerson { rect: p.rect.to_vec(), parts: p.parts.iter().map(|p| p.name().to_string()).collect(), main: p.main }).collect()
    }

    /// The part called `name` of `person` (1: the first from the left; 0: everyone; below 0: the main
    /// one) as a mask's component: `{"name", "shape": {"kind": "prompt", …}}`. Empty when there is none.
    pub fn component(&self, name: String, person: i32) -> Result<String, MobileError> {
        let (part, who) = (part(&name)?, whose(person));
        let found = self.lock().selected(part, who);
        Ok(if found.is_empty() { String::new() } else { parts::component(part, who, &found).to_string() })
    }
}

#[uniffi::export]
impl MobileSession {
    /// Every one of `kinds` that is a part of a person ([`crate::PresetInfo::selects`]: "hair", "hair, main person")
    /// as `finder` has it on photo `id`: [`Self::set_selection`] for them. Those that aren't on the photo are known
    /// to be missing then. Blocks.
    pub fn set_parts(&self, id: u64, finder: &PartsFinder, kinds: Vec<String>) {
        for kind in kinds {
            let Some((part, who)) = Part::of(&kind) else { continue };
            let found = finder.lock().selected(part, who);
            self.lock().set_ai_found(PhotoId(id), &kind, found);
        }
    }

    /// Which parts preset `preset` asks for that were looked for on photo `id` and aren't on it: their names.
    pub fn parts_missing(&self, id: u64, preset: String) -> Vec<String> {
        let s = self.lock();
        let Some(p) = s.presets.iter().find(|p| p.id == preset) else { return Vec::new() };
        s.ai_missing(PhotoId(id), &p.settings).into_iter().filter_map(Part::of).map(|(p, _)| p.name().to_string()).collect()
    }

    /// Whether preset `preset` is only masks, and none of what they select is on photo `id`.
    pub fn parts_nothing(&self, id: u64, preset: String) -> bool {
        let s = self.lock();
        s.presets.iter().find(|p| p.id == preset).is_some_and(|p| s.ai_nothing(PhotoId(id), &p.settings))
    }

    /// Where the middle of somebody's head or body ([`PartsPerson::rect`]'s upper part) is on photo `id` as
    /// the editor shows it (`[x, y]`, 0 to 1); empty when that isn't on it.
    pub fn parts_place(&self, id: u64, rect: Vec<f64>) -> Vec<f64> {
        let (Some(frame), Ok([x0, y0, x1, y1])) = (self.lock().view_frame(PhotoId(id)), <[f64; 4]>::try_from(rect)) else { return Vec::new() };
        let at = frame.mask_to_out(1, 1)(lightcraft_geom::Point::new((x0 + x1) / 2.0, y0 + (y1 - y0) * 0.12));
        at.filter(|p| (0.0..=1.0).contains(&p.x) && (0.0..=1.0).contains(&p.y)).map(|p| vec![p.x, p.y]).unwrap_or_default()
    }

    /// Where the parts called `names` of `person` ([`PartsFinder::component`]) are on photo `id` as the
    /// editor shows it, on `width` × `height` places: 0 to 255 each. Blocks.
    pub fn parts_shown(&self, id: u64, finder: &PartsFinder, names: Vec<String>, person: i32, width: u32, height: u32) -> Result<Vec<u8>, MobileError> {
        let names = names.iter().map(|n| part(n)).collect::<Result<Vec<Part>, _>>()?;
        let frame = self.lock().view_frame(PhotoId(id)).ok_or(MobileError::NoPhoto(id))?;
        let cover = finder.lock().coverage(&names, whose(person));
        let (w, h) = (width.max(1) as usize, height.max(1) as usize);
        let to = frame.out_to_mask(w, h);
        let mut out = vec![0u8; w * h];
        for (y, row) in out.chunks_exact_mut(w).enumerate() {
            for (x, v) in row.iter_mut().enumerate() {
                let p = to.apply(lightcraft_geom::Point::new(x as f64 + 0.5, y as f64 + 0.5));
                if (0.0..1.0).contains(&p.x) && (0.0..1.0).contains(&p.y) {
                    *v = (cover(p.x, p.y) * 255.0).round() as u8;
                }
            }
        }
        Ok(out)
    }
}
