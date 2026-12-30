//! Developing a cleaned (AI-denoised) picture, or a part of it, exactly as the photo's own source was developed,
//! without reading the photo's pixels again.

use super::load::load_bytes_now;
use super::{Arc, CameraColourModel, Orientation, Rgb32f};
use crate::media::{RawDecode, ShownPart};
use lightcraft_denoise::lean::{Area, HalfRgb};
use lightcraft_raw::RawImage;

/// How a raw file's camera RGB became its source: the colour it was given, the crop and the way it was turned.
pub(crate) struct TwinColour {
    pub(super) wb: [f32; 3],
    pub(super) matrix: lightcraft_color::Mat3,
    pub(super) gain: f32,
    pub(super) tables: Option<lightcraft_raw::profile::ProfileTables>,
    pub(super) hue_sat: Option<lightcraft_raw::profile::HsvTable>,
    pub(super) orientation: Orientation,
    /// The photo inside the sensor's active area.
    pub(super) crop: Area,
    pub(super) active: (usize, usize),
}

/// The photo inside `raw`'s active area, when nothing but a crop lies between the two (no warp of the file's own, no
/// stretched pixels).
pub(crate) fn plain_crop(raw: &RawImage) -> Option<Area> {
    let a = raw.active_area;
    let c = raw.develop_crop(a.width, a.height);
    let plain = raw.opcodes.list3.iter().all(|op| op.is_lens_correction()) && (raw.pixel_aspect - 1.0).abs() < 1e-3;
    plain.then_some(Area { x0: c.x, y0: c.y, x1: c.x + c.width, y1: c.y + c.height })
}

/// The colour of the raw file `bytes` decoded as `with` says; `None` when a cleaned picture of it can't be developed
/// this way (the ordinary load does it).
pub(crate) fn twin_colour(bytes: Vec<u8>, with: RawDecode<'_>) -> Option<TwinColour> {
    let mut colour = None;
    rayon::scope(|_| load_bytes_now(bytes.into(), usize::MAX, None, false, with, Some(&mut colour))).ok()?;
    colour
}

impl TwinColour {
    fn finish(&self, mut img: Rgb32f) -> Rgb32f {
        let hue_sat = self.hue_sat.as_ref().and_then(crate::camera_preview::HueSat::new);
        let model =
            CameraColourModel { wb: self.wb, matrix: self.matrix, gain: self.gain, tables: self.tables.as_ref(), hue_sat: hue_sat.as_ref() };
        model.rebuild_highlights(&mut img);
        model.apply(&mut img);
        img.into_oriented(self.orientation)
    }

    /// The whole photo, as its source is.
    pub(crate) fn whole(&self, picture: HalfRgb) -> Option<Rgb32f> {
        let img = ((picture.width, picture.height) == self.active).then(|| picture.part(self.crop)).flatten()?;
        drop(picture);
        Some(self.finish(img))
    }

    /// The finished `area` of the picture so far, and where it belongs in the photo's source.
    pub(crate) fn part(&self, picture: &HalfRgb, area: Area, key: &str) -> Option<ShownPart> {
        let c = self.crop;
        let area = Area { x0: area.x0.max(c.x0), y0: area.y0.max(c.y0), x1: area.x1.min(c.x1), y1: area.y1.min(c.y1) };
        if (picture.width, picture.height) != self.active || area.is_empty() {
            return None;
        }
        let image = self.finish(picture.part(area)?);
        let (w, h) = ((c.x1 - c.x0) as f64, (c.y1 - c.y0) as f64);
        let turn = |x: usize, y: usize| self.orientation.map((x - c.x0) as f64, (y - c.y0) as f64, w, h);
        let (a, b) = (turn(area.x0, area.y0), turn(area.x1, area.y1));
        let size = if self.orientation.swaps_axes() { (c.y1 - c.y0, c.x1 - c.x0) } else { (c.x1 - c.x0, c.y1 - c.y0) };
        Some(ShownPart::new(key, (a.0.min(b.0).round() as usize, a.1.min(b.1).round() as usize), size, Arc::new(image)))
    }
}
