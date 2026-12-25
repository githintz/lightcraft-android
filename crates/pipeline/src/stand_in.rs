//! A camera's own picture of a raw, brought back to what the raw would have given, so that it is developed as the raw.
//!
//! The phone shows and edits the picture inside a raw until the raw itself is there (a High Efficiency NEF for good:
//! only its picture can be read). That picture has the camera's tone curve in it. Highlights, Shadows, Exposure or
//! white balance would find the photo a stop or two brighter than on the raw, and a portrait preset (Highlights -59,
//! Shadows +89) that brightens the raw a little darkened the picture by 21 levels. Here a usual camera curve is taken
//! out of the picture and given to the tone map instead, where a raw has its own: unedited the picture looks as before,
//! and an edit or a preset acts as on the raw.

use rayon::prelude::*;

use crate::SourceInfo;
use crate::tone::CameraTone;
use lightcraft_color::{camera_curve, luminance_2020};
use lightcraft_raster::Rgb32f;

fn curve() -> Option<&'static CameraTone> {
    static CURVE: std::sync::OnceLock<Option<CameraTone>> = std::sync::OnceLock::new();
    CURVE.get_or_init(|| CameraTone::new(*camera_curve::knots())).as_ref()
}

/// Take the usual camera curve out of `img`, a camera's picture (linear, as it is shown), and note it in `info`
/// ([`SourceInfo::stands_for_raw`] from then on). Nothing for a raw, or a picture this was done to already.
pub fn to_scene(img: &mut Rgb32f, info: &mut SourceInfo) {
    let Some(tone) = curve().filter(|_| !info.raw && info.camera_tone.is_none()) else { return };
    let knots = tone.knots();
    img.data.par_chunks_mut(1 << 14).for_each(|px| {
        for c in px {
            let k = camera_curve::undo(knots, luminance_2020(*c));
            *c = c.map(|v| v * k);
        }
    });
    info.camera_tone = Some(*tone);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{RenderRequest, render};
    use lightcraft_develop::DevelopSettings;

    fn picture() -> Rgb32f {
        // greys of every level on top, colours below
        let mut img = Rgb32f::filled(256, 32, [0.0; 3]);
        for (i, c) in img.data.iter_mut().enumerate() {
            let v = lightcraft_color::transfer::srgb_to_linear((i % 256) as f32 / 255.0);
            *c = if i < 256 * 16 { [v; 3] } else { [v, v * 0.6, v * 0.35] };
        }
        img
    }

    #[test]
    fn unedited_it_looks_as_before() {
        let before = picture();
        let (mut after, mut info) = (before.clone(), SourceInfo::default());
        to_scene(&mut after, &mut info);
        assert!(info.stands_for_raw() && !info.raw);
        assert_ne!(after.data, before.data);
        let req = RenderRequest::fit(256, 32);
        let s = DevelopSettings::default();
        let (a, b) = (render(&before, &SourceInfo::default(), &s, &req).image, render(&after, &info, &s, &req).image);
        for (i, (a, b)) in a.data.iter().zip(&b.data).enumerate() {
            assert!((0..3).all(|c| a[c].abs_diff(b[c]) <= 1), "{i}: {a:?} {b:?}");
        }
        // once only, and never to a raw
        let (again, tone) = (after.clone(), info.camera_tone);
        to_scene(&mut after, &mut info);
        assert!(after.data == again.data && info.camera_tone == tone);
        let mut raw = SourceInfo { raw: true, ..Default::default() };
        to_scene(&mut after, &mut raw);
        assert!(after.data == again.data && raw.camera_tone.is_none());
    }

    #[test]
    fn a_preset_acts_as_on_the_raw() {
        // the raw the camera made the picture from: the same scene and curve, known as a raw's
        let before = picture();
        let (mut scene, mut stand_in) = (before.clone(), SourceInfo::default());
        to_scene(&mut scene, &mut stand_in);
        let raw = SourceInfo { raw: true, relative_wb: true, camera_tone: stand_in.camera_tone, ..Default::default() };
        let base = DevelopSettings::default();
        let preset = serde_json::json!({"light": {"exposure": 0.3, "contrast": -7, "highlights": -59, "shadows": 89, "whites": 54, "blacks": -41}});
        let s = base.merged(&preset).unwrap();
        let req = RenderRequest::fit(256, 32);
        let (a, b) = (render(&scene, &raw, &s, &req).image, render(&scene, &stand_in, &s, &req).image);
        for (i, (a, b)) in a.data.iter().zip(&b.data).enumerate() {
            assert!((0..3).all(|c| a[c].abs_diff(b[c]) <= 1), "{i}: {a:?} {b:?}");
        }
    }

    #[test]
    fn the_curve_is_undone_exactly() {
        let tone = curve().unwrap();
        for i in 1..=1000 {
            let y = i as f32 / 1000.0;
            let back = tone.apply_rolloff(y * camera_curve::undo(tone.knots(), y));
            assert!((back - y).abs() < 2e-3, "{y}: {back}");
        }
    }
}
