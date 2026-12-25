//! A white balance written in Kelvin on a picture that has no Kelvin scale of its own: the JPEG inside a raw, a
//! preview standing in for one, or a raw without matrices. Such a picture is edited relative to its as-shot white
//! (6500 K / 0), where 4850 K would be a strong blue whatever the light was. The number is read as what it means on
//! the raw instead: the change from the white the camera used ([`SourceInfo::camera_white`]) to it.

use crate::SourceInfo;
use lightcraft_develop::{DevelopSettings, WbMode, WbScale};

/// Whether `s` holds a white balance written in Kelvin (a preset made on a raw, an edit from a device that has the
/// raw) for a source that is edited relative to its as-shot white.
fn foreign_kelvin(info: &SourceInfo, s: &DevelopSettings) -> bool {
    (!info.raw || info.relative_wb) && s.wb.scale == WbScale::Kelvin && s.wb.mode != WbMode::AsShot
}

/// The Kelvin white balance of `s` on `info`'s relative scale, when it has one there: the values that turn the
/// colours as the raw's do ([`crate::local::kelvin_to_legacy`]), or as shot when the camera's white isn't known.
pub(crate) fn on_relative_scale(info: &SourceInfo, s: &DevelopSettings) -> Option<(f64, f64)> {
    if !foreign_kelvin(info, s) {
        return None;
    }
    let (t, tint) = s.wb.mode.preset().unwrap_or((s.wb.temp, s.wb.tint));
    let set = info.camera_white.and_then(|w| {
        // (exactly the camera's own white: exactly as shot, not a rounding away from it)
        let same = (t - w.0).abs() < 1e-9 && (tint - w.1).abs() < 1e-9;
        if same { None } else { crate::local::kelvin_to_legacy(t, tint, w) }
    });
    Some(set.unwrap_or((info.as_shot_temp, info.as_shot_tint)))
}
