//! Glow and Halation: light that spreads around the bright parts of a photo.
//!
//! Glow is what a diffusion filter (or a lens in mist) does: a soft light in the lamp's own colour
//! around everything close to white. Halation is the red-orange edge of colour film without its
//! anti-halation layer: light goes through the film, bounces off its back and exposes the red
//! layer again a little further away.
//!
//! Both are measured on one small picture of the whole output frame ([`PROXY_EDGE`]), whatever is
//! drawn: a preview, a zoomed window and an export share it, so they show the same light, also
//! from lamps outside the window. Each pixel then adds what the smooth map holds at its place. The
//! map is made on the CPU for both renderers, which add it in the same way (`wgsl/glow.wgsl`).
//!
//! "Keep subject clear" takes the light off the subject again ([`clearing`]): in the map, so that both renderers have
//! it, and softly, so that a rim of light stays around it. What the map holds is all that is added, so nothing else
//! of the photo changes there.
//!
//! It is added to the scene-linear picture (white-balanced, retouched and denoised, before
//! exposure), so the tone curve rolls the light off as it does the lamp itself. How bright a part
//! is counts after Exposure, as it is seen.

use std::sync::{Arc, Mutex};

use lightcraft_color::luminance_2020;
use lightcraft_develop::{DevelopSettings, Mask, clear_area};
use lightcraft_raster::{Image, Plane, Rgb32f, blur, resample::Filter};
use rayon::prelude::*;

use crate::geometry::Frame;
use crate::{Plan, SourceInfo, masks};

/// Long edge of the picture the light is measured on.
pub const PROXY_EDGE: usize = 1024;
/// Where a part starts to give light, and where it counts as a lamp (linear, 1 = white): for Glow, and for
/// Halation, which takes more light to show.
const BRIGHT: (f32, f32) = (0.45, 1.0);
const BRIGHT_FILM: (f32, f32) = (0.62, 1.0);
/// A sensor cuts off at white what a lamp really gives: how much brighter one is taken to be.
const LAMP: f32 = 12.0;
/// The brightest a source pixel counts, so one broken pixel can't flood the photo.
const SOURCE_MAX: f32 = 16.0;
/// Glow's blurs: standard deviation as a share of the photo's long edge, and weight.
const GLOW: [(f64, f32); 4] = [(0.0040, 0.14), (0.012, 0.28), (0.036, 0.34), (0.100, 0.24)];
/// Halation's, much closer to the edge of the light.
const HALATION: [(f64, f32); 2] = [(0.0030, 0.62), (0.0095, 0.38)];
/// The light Halation adds (linear Rec.2020): the red layer, a little of the green, none of the blue.
pub const HALATION_TINT: [f32; 3] = [1.0, 0.27, 0.04];
/// Halation shows on what is darker than this, and not at all on what is brighter: a lamp, snow or a white wall
/// keeps its colour, its edge turns red.
pub const HALATION_EDGE: (f32, f32) = (0.20, 0.80);
/// Glow is held back on what is bright itself ...
pub const GLOW_HOLD: (f32, f32) = (0.15, 0.90);
/// ... down to this share, so that snow, clouds and white walls keep their detail.
pub const GLOW_LEFT: f32 = 0.15;
/// Added light levels off here, so a bright sky gets a haze and not a white-out.
const LEVEL_OFF: f32 = 0.60;
/// The light at 100 on the sliders.
const GLOW_FULL: f32 = 1.5;
const HALATION_FULL: f32 = 3.0;

/// How the subject's outline is softened before light is kept off it: a blur (share of the photo's long edge), where
/// in it the clearing starts and is whole, and its weight. Both begin inside of the outline, so the light that comes
/// round an edge stays there; the narrow one leaves a thin rim, the wide one some of the haze farther in.
const CLEAR: [(f64, (f32, f32), f32); 2] = [(0.0055, (0.50, 0.97), 0.8), (0.016, (0.55, 1.0), 0.2)];
/// And the outline itself, so that no step shows where it is hard.
const CLEAR_EDGE: f64 = 0.0012;

/// The two sliders as 0..1, and the exposure's gain.
#[derive(Clone, Copy, Debug, PartialEq)]
struct Amounts {
    glow: f32,
    halation: f32,
    gain: f32,
}

fn amounts(s: &DevelopSettings) -> Option<Amounts> {
    let of = |v: f64| if v.is_finite() { (v.clamp(0.0, 100.0) / 100.0) as f32 } else { 0.0 };
    let (glow, halation) = (of(s.effects.glow), of(s.effects.halation));
    let gain = 2f32.powf(s.light.exposure as f32);
    (s.section_enabled("effects") && glow + halation > 0.0 && gain.is_finite() && gain > 0.0).then_some(Amounts { glow, halation, gain })
}

/// Whether `s` adds any light.
pub fn active(s: &DevelopSettings) -> bool {
    amounts(s).is_some()
}

/// What the added light depends on besides the picture before it.
pub(crate) fn key(s: &DevelopSettings) -> Option<([u32; 3], Option<(u32, u64)>)> {
    let clear = || kept_clear(s).map(|(k, m)| (k.to_bits(), area_key(&m, s)));
    amounts(s).map(|a| ([a.glow, a.halation, a.gain].map(f32::to_bits), clear()))
}

/// How much light is kept off which area; `None` where none is.
fn kept_clear(s: &DevelopSettings) -> Option<(f32, Mask)> {
    let k = s.clear_amount();
    if k <= 0.0 { None } else { Some((k, clear_area::standing(s.glow_clear.as_ref()?)?)) }
}

fn area_key(m: &Mask, s: &DevelopSettings) -> u64 {
    masks::alpha_key(m, masks::AlphaKeys { geo: 0, image: 0 }, s.light.exposure as f32)
}

/// The light to add, for the whole output frame.
pub struct GlowMap {
    /// Glow's light (linear, before exposure) and Halation's strength.
    pub light: Image<[f32; 4]>,
    pub gain: f32,
}

/// Where a render's pixels lie on the map: the offset of its first pixel and the scale, per axis.
#[derive(Clone, Copy, Debug)]
pub struct Place {
    pub offset: [f32; 2],
    pub scale: [f32; 2],
}

impl GlowMap {
    pub fn place(&self, p: &Plan<'_>) -> Place {
        let (fx, fy, fw, fh) = match p.frame.view {
            Some(v) => (v.x, v.y, v.full_w, v.full_h),
            None => (0.0, 0.0, p.w as f64, p.h as f64),
        };
        let sx = self.light.width as f64 / fw.max(1.0);
        let sy = self.light.height as f64 / fh.max(1.0);
        Place { offset: [((fx + 0.5) * sx - 0.5) as f32, ((fy + 0.5) * sy - 0.5) as f32], scale: [sx as f32, sy as f32] }
    }

    /// The map at a place in its own pixels, between its four neighbours.
    fn at(&self, x: f32, y: f32) -> [f32; 4] {
        let axis = |v: f32, n: usize| {
            let v = v.clamp(0.0, (n - 1) as f32);
            let i = (v as usize).min(n - 1);
            (i, (i + 1).min(n - 1), v - i as f32)
        };
        let ((x0, x1, tx), (y0, y1, ty)) = (axis(x, self.light.width), axis(y, self.light.height));
        let (a, b) = (y0 * self.light.width, y1 * self.light.width);
        let d = &self.light.data;
        let (p00, p10, p01, p11) = (d[a + x0], d[a + x1], d[b + x0], d[b + x1]);
        std::array::from_fn(|i| {
            let top = p00[i] + (p10[i] - p00[i]) * tx;
            let bottom = p01[i] + (p11[i] - p01[i]) * tx;
            top + (bottom - top) * ty
        })
    }
}

#[inline]
fn smooth((e0, e1): (f32, f32), x: f32) -> f32 {
    let t = ((x - e0) / (e1 - e0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// Adds the light of the plan's Glow and Halation to its scene-linear picture.
pub(crate) fn apply(img: &mut Rgb32f, src: &Rgb32f, info: &SourceInfo, plan: &Plan<'_>) {
    if let Some(map) = map(src, info, plan) {
        add(img, &map, plan);
    }
}

/// [`apply`] with the light already measured.
pub fn add(img: &mut Rgb32f, map: &GlowMap, plan: &Plan<'_>) {
    let w = img.width;
    if w == 0 || map.light.data.is_empty() {
        return;
    }
    let Place { offset, scale } = map.place(plan);
    img.data.par_chunks_mut(w).enumerate().for_each(|(y, row)| {
        let my = offset[1] + y as f32 * scale[1];
        for (x, c) in row.iter_mut().enumerate() {
            let [r, g, b, halo] = map.at(offset[0] + x as f32 * scale[0], my);
            let own = luminance_2020(*c) * map.gain;
            let edge = halo * (1.0 - smooth(HALATION_EDGE, own));
            let k = 1.0 - (1.0 - GLOW_LEFT) * smooth(GLOW_HOLD, own);
            *c = [c[0] + r * k + edge * HALATION_TINT[0], c[1] + g * k + edge * HALATION_TINT[1], c[2] + b * k + edge * HALATION_TINT[2]];
        }
    });
}

/// The light `plan` adds; `None` when both sliders are at 0.
pub fn map(src: &Rgb32f, info: &SourceInfo, plan: &Plan<'_>) -> Option<GlowMap> {
    let a = amounts(&plan.settings)?;
    if src.data.is_empty() {
        return None;
    }
    let mut frame = plan.full.0.clone();
    // (without negative lobes: an overshoot at a lamp's edge would be light of its own)
    frame.downscale = Filter::Bilinear;
    let (nw, nh) = frame.native_size();
    let edge = (nw.max(nh).round() as usize).clamp(1, PROXY_EDGE);
    let (w, h) = frame.fit(edge, edge);
    let (key, picture) = picture(src, info, plan, &frame, w, h);
    let ppl = frame.px_per_long(w);
    let mut light = crate::timed("glow map", || measure(&picture, ppl, a));
    if let Some((k, area)) = kept_clear(&plan.settings) {
        let c = clearing(&area, &plan.settings, &frame, key, &picture, ppl);
        light.data.par_iter_mut().zip(&c.data).for_each(|(l, c)| *l = l.map(|v| v * (1.0 - k * c)));
    }
    Some(GlowMap { light, gain: a.gain })
}

/// How much of the light is kept off each place of the small picture, 0..1, at the slider's 100: the area itself, its
/// edge drawn in ([`CLEAR`]).
fn clearing(area: &Mask, s: &DevelopSettings, frame: &Frame, picture: u64, img: &Rgb32f, px_per_long: f64) -> Arc<Plane> {
    static LAST: Mutex<Option<(u64, Arc<Plane>)>> = Mutex::new(None);
    let last = || LAST.lock().unwrap_or_else(std::sync::PoisonError::into_inner);
    let key = crate::hash_of((picture, area_key(area, s)));
    if let Some((_, c)) = last().as_ref().filter(|l| l.0 == key) {
        return c.clone();
    }
    let c = Arc::new(crate::timed("glow clearing", || {
        let log_l = img.map(crate::local::log_lum);
        let ev = s.light.exposure as f32;
        let own = masks::evaluate_one(area, frame, img.width, img.height, img, &log_l, ev, None);
        let blurred = |share: f64| blur::gaussian(&own, ((share * px_per_long) as f32).max(0.5));
        let mut out = blurred(CLEAR_EDGE);
        let soft = CLEAR.map(|(share, band, weight)| (blurred(share), band, weight));
        out.data.par_iter_mut().enumerate().for_each(|(i, v)| {
            let k: f32 = soft.iter().map(|(p, band, weight)| smooth(*band, p.data[i]) * weight).sum();
            *v = (*v * k).clamp(0.0, 1.0);
        });
        out
    }));
    *last() = Some((key, c.clone()));
    c
}

/// The whole frame in small, as the render sees it before noise reduction (what was removed gives no light), and its key.
fn picture(src: &Rgb32f, info: &SourceInfo, plan: &Plan<'_>, frame: &Frame, w: usize, h: usize) -> (u64, Arc<Rgb32f>) {
    /// (one photo at a time is edited; the second is its other crop or the photo before)
    const KEEP: usize = 2;
    let s = &*plan.settings;
    let ppl = frame.px_per_long(w);
    let key = crate::hash_of((
        crate::optics::fingerprint(src),
        (format!("{frame:?}"), w, h),
        crate::local::wb_matrix_for(info, s).map(|m| m.map(|r| r.map(f32::to_bits))),
        crate::negative::enabled(s).then(|| format!("{:?}", s.negative)),
        info.local_tone.as_ref().filter(|_| crate::local_tone::enabled(info, s)).map(|l| Arc::as_ptr(l) as usize),
        format!("{:?}", s.spots),
        plan.removals.iter().map(crate::removal::Placed::key).collect::<Vec<_>>(),
        s.process.process(),
    ));
    if let Some(e) = cache().iter().find(|e| e.0 == key) {
        return (key, e.1.clone());
    }
    let img = Arc::new(crate::timed("glow picture", || {
        let mut img = frame.sample(src, w, h);
        crate::removal::apply(&mut img, None, &plan.removals, frame, ppl);
        crate::negative::apply_in(&mut img, s, Some(frame));
        crate::local_tone::apply_in(&mut img, info, s, frame);
        crate::local::white_balance(&mut img, info, s);
        crate::spots::apply(&mut img, &s.spots, frame, ppl, crate::spots::HealMethod::of(s));
        img
    }));
    let mut c = cache();
    c.push((key, img.clone()));
    if c.len() > KEEP {
        c.remove(0);
    }
    (key, img)
}

static CACHE: Mutex<Vec<(u64, Arc<Rgb32f>)>> = Mutex::new(Vec::new());

fn cache() -> std::sync::MutexGuard<'static, Vec<(u64, Arc<Rgb32f>)>> {
    CACHE.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
}

/// Bytes the kept small pictures take.
pub fn cache_bytes() -> usize {
    cache().iter().map(|e| e.1.data.len() * size_of::<[f32; 3]>()).sum()
}

/// Lets go of the kept small pictures.
pub fn clear_cache() {
    cache().clear();
}

/// The light `a` spreads from the bright parts of `img`.
fn measure(img: &Rgb32f, px_per_long: f64, a: Amounts) -> Image<[f32; 4]> {
    // what gives light, as it is seen (after exposure)
    let source_from = |bright: (f32, f32)| img.map(|c| {
        let c = c.map(|v| if v.is_finite() { (v * a.gain).max(0.0) } else { 0.0 });
        let y = luminance_2020(c);
        let t = smooth(bright, y);
        let k = t * (1.0 + (LAMP - 1.0) * t * t * t);
        c.map(|v| (v * k).min(SOURCE_MAX))
    });
    let sigma = |share: f64| ((share * px_per_long) as f32).max(0.5);
    let mut light: Image<[f32; 4]> = Image { width: img.width, height: img.height, data: vec![[0.0; 4]; img.data.len()] };
    if a.glow > 0.0 {
        let source = source_from(BRIGHT);
        for (share, weight) in GLOW {
            let b = blur::gaussian(&source, sigma(share));
            light.data.par_iter_mut().zip(&b.data).for_each(|(l, b)| (0..3).for_each(|i| l[i] += b[i] * weight));
        }
    }
    if a.halation > 0.0 {
        let grey = source_from(BRIGHT_FILM).map(luminance_2020);
        for (share, weight) in HALATION {
            let b = blur::gaussian(&grey, sigma(share));
            light.data.par_iter_mut().zip(&b.data).for_each(|(l, b)| l[3] += b * weight);
        }
    }
    light.data.par_iter_mut().for_each(|l| {
        let y = luminance_2020([l[0], l[1], l[2]]);
        let g = GLOW_FULL * a.glow / (1.0 + y / LEVEL_OFF) / a.gain;
        *l = [l[0] * g, l[1] * g, l[2] * g, l[3] * HALATION_FULL * a.halation / (1.0 + l[3] / LEVEL_OFF) / a.gain];
    });
    light
}
