//! The look of photos edited in LightCraft for Android before it took over the desktop's rendering (process V31).
//!
//! The app had Whites, Shadows and Dehaze of its own, fitted to other photos, under the process numbers it wrote: V7
//! and V13. Drawn as the desktop draws those numbers, a photo with Whites +54 and Shadows +89 (a portrait preset)
//! came out 18 levels darker than it was. Here those three keep the strength they had in the app, so an edit made
//! before stays about as it was; a new edit is made on the latest process and has none of this.

use craft_develop::light_v3::{LUT_N, Mode, Operator};
use lightcraft_develop::{DevelopSettings, Process};

use crate::SourceInfo;

/// Shadows of the app over the desktop's, measured on three photos at -40 to +80.
const SHADOWS: f32 = 1.4;
/// Dehaze above 0, as [`SHADOWS`].
const DEHAZE: f32 = 0.85;

fn applies(s: &DevelopSettings) -> bool {
    matches!(s.process.process(), Process::V7 | Process::V13)
}

/// Global Shadows (`v`, -1 to 1, as the process takes it) with the strength it had.
pub(crate) fn shadows(s: &DevelopSettings, v: f32) -> f32 {
    if applies(s) { v * SHADOWS } else { v }
}

/// Global Dehaze (`v`, -1 to 1) with the strength it had.
pub(crate) fn dehaze(s: &DevelopSettings, v: f32) -> f32 {
    if applies(s) && v > 0.0 { v * DEHAZE } else { v }
}

/// Whether Whites follows the tone map as [`whites`] instead of being part of it. A raw without a camera curve keeps
/// the desktop's.
pub(crate) fn own_whites(s: &DevelopSettings, info: &SourceInfo) -> bool {
    applies(s) && s.light.whites.is_finite() && s.light.whites != 0.0 && !(info.raw && info.camera_tone.is_none())
}

/// The app's Whites on display values: above 0 the mid-tones and highlights brighten towards white, below 0 the upper
/// tones dim. On a picture that isn't a raw, each channel brightens by itself.
pub(crate) fn whites(s: &DevelopSettings, info: &SourceInfo) -> Option<Operator> {
    if !own_whites(s, info) {
        return None;
    }
    let w = (s.light.whites / 100.0).clamp(-1.0, 1.0) as f32;
    let smooth = |a: f32, b: f32, x: f32| {
        let t = ((x - a) / (b - a)).clamp(0.0, 1.0);
        t * t * (3.0 - 2.0 * t)
    };
    let mut lut = Box::new([0.0f32; LUT_N]);
    for (i, slot) in lut.iter_mut().enumerate() {
        let p = lightcraft_color::transfer::srgb_to_linear(i as f32 / (LUT_N - 1) as f32).powf(1.0 / 2.2);
        let k = if w > 0.0 { 0.4469 * w * smooth(0.0209, 0.4361, p) } else { 0.0982 * w * smooth(0.2, 0.6, p) };
        let o = (p * (1.0 + k)).max(0.0).powf(2.2);
        // a short shoulder into white
        let d = (o - 0.95).clamp(0.0, 0.1);
        *slot = (o.min(0.95) + d - d * d / 0.2).min(1.0);
    }
    let (mode, weight) = if w > 0.0 && !info.raw && !info.stands_for_raw() { (Mode::PerChannel, 1.0) } else { (Mode::Luminance, 0.0) };
    Some(Operator { mode, weight, lut })
}
