//! What the phone app's mask panel adds to the mask shapes: colour ranges picked as areas and by hue
//! first, luminance ranges that select by rank in the photo, the pickers behind both, and the soft
//! ("spread") brush. The desktop's shapes are in [`crate::masks`], which re-exports this module.

use lightcraft_raster::Rgb32f;

fn smooth(e0: f32, e1: f32, x: f32) -> f32 {
    let t = ((x - e0) / (e1 - e0).max(1e-9)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

/// A colour range's samples as OkLab boxes (low and high corners): a sampled colour is a box of
/// no size, an area the box its colours span (CPU here, `mask.wgsl` kind 3; both take these).
pub fn color_range_boxes(samples: &[[f64; 3]], area: Option<&[[f64; 3]; 2]>) -> Vec<[[f32; 3]; 2]> {
    let f = |s: &[f64; 3]| s.map(|v| v as f32);
    samples.iter().map(|s| [f(s), f(s)]).chain(area.map(|[lo, hi]| [f(lo), f(hi)])).collect()
}

/// How a colour range selects (CPU here, `mask.wgsl` kind 3 alike): its boxes
/// ([`color_range_boxes`]) with each one's weight on lightness, the distance
/// ([`color_box_distance`]) up to which a pixel is fully selected and the one at which it has
/// left the selection, and whether pixels are compared toned down ([`crate::masks::tonemap_for_select`]).
pub struct ColorSelect {
    pub boxes: Vec<[[f32; 3]; 2]>,
    pub l_weights: Vec<f32>,
    pub full: f32,
    pub tol: f32,
    pub toned: bool,
}

/// [`ColorSelect`] for a colour range. By default: toned down, L at half weight, fully selected to
/// half of [`crate::masks::color_range_tolerance`]. `hue_first`, as the reference selects (fitted to its masks
/// over our test photos, 2026-10-12): the scene colour as it is, fading out from the sample itself
/// to 0.025 + 0.0008 × Refine, lightness weighed 1 / (5.92 + 92 × the sample's chroma) — a grey
/// sample takes greys up to ~0.36 lighter or darker (at Refine 50), a blue one only blues, of
/// nearly any lightness. Near black ([`hue_first_dark`]) its hue means nothing: the selection
/// fades out (the reference leaves the black of space out of a blue pick).
pub fn color_select(samples: &[[f64; 3]], refine: f64, area: Option<&[[f64; 3]; 2]>, hue_first: bool) -> ColorSelect {
    // (a settings value built in code can skip the deserializer's cap: cost is pixels x samples)
    let samples = samples.get(..lightcraft_develop::MAX_COLOR_RANGE_SAMPLES).unwrap_or(samples);
    let boxes = color_range_boxes(samples, area);
    if !hue_first {
        let tol = crate::masks::color_range_tolerance(refine);
        return ColorSelect { l_weights: vec![0.5; boxes.len()], boxes, full: tol * 0.5, tol, toned: true };
    }
    let l_weights = boxes
        .iter()
        .map(|[lo, hi]| {
            let (a, b) = ((lo[1] + hi[1]) * 0.5, (lo[2] + hi[2]) * 0.5);
            1.0 / (5.92 + 92.0 * a.hypot(b))
        })
        .collect();
    let tol = 0.025 + 0.0008 * refine.clamp(0.0, 100.0) as f32;
    ColorSelect { boxes, l_weights, full: 0.0, tol, toned: false }
}

/// How much of a hue-first selection a pixel of OkLab lightness `l` keeps: none below 0.1 (about
/// sRGB 4/255), all from 0.2 (about 20/255) up (the reference selects greys from 32/255).
#[inline]
pub fn hue_first_dark(l: f32) -> f32 {
    smooth(0.1, 0.2, l)
}

/// How far OkLab colour `lab` is from box `b` (none inside it): a and b at full weight, L at
/// `l_weight` ([`ColorSelect`]).
#[inline]
pub fn color_box_distance(lab: [f32; 3], b: &[[f32; 3]; 2], l_weight: f32) -> f32 {
    let off = |k: usize| (b[0][k] - lab[k]).max(lab[k] - b[1][k]).max(0.0);
    (off(1).powi(2) + off(2).powi(2) + (l_weight * off(0)).powi(2)).sqrt()
}

/// Luminance range masks select on a 0..1 scale of log luminance (−8..+4 EV around middle grey,
/// exposure applied). Their picker and slider show lightness 0..1 instead: CIE L* / 100 of the
/// scene luminance, white at 1. Lightness 1 is the top of the scale (everything brighter included),
/// 0 its foot.
pub fn range_from_lightness(l: f64) -> f64 {
    if l >= 1.0 {
        return 1.0;
    }
    if l <= 0.0 {
        return 0.0;
    }
    let lstar = l * 100.0;
    let y = if lstar > 8.0 { ((lstar + 16.0) / 116.0).powi(3) } else { lstar / 903.3 };
    (((y / f64::from(crate::tone::GREY)).log2() + 8.0) / 12.0).clamp(0.0, 1.0)
}

/// The lightness (0..1) a luminance range value stands for: the inverse of [`range_from_lightness`].
pub fn lightness_from_range(v: f64) -> f64 {
    if v >= 1.0 {
        return 1.0;
    }
    if v <= 0.0 {
        return 0.0;
    }
    let y = f64::from(crate::tone::GREY) * (12.0 * v - 8.0).exp2();
    let lstar = if y > 0.008856 { 116.0 * y.cbrt() - 16.0 } else { 903.3 * y };
    (lstar / 100.0).min(1.0)
}

/// A luminance range picked at lightness `l` (a point) or over lightness `l`..`u` (an area): fully
/// selected from 0.1 below a point (an area's darkest) to 0.1 above it (its lightest), fading out
/// over 0.25 more on each side; as `(lo, hi, lo_feather, hi_feather)` on the range scale.
pub fn picked_luminance_range(l: f64, u: Option<f64>) -> (f64, f64, f64, f64) {
    let (lower, upper) = match u {
        Some(u) => (l.min(u), l.max(u)),
        None => (l - 0.1, l + 0.1),
    };
    let r = |v: f64| range_from_lightness(v.clamp(0.0, 1.0));
    let (lo, hi) = (r(lower), r(upper));
    (lo, hi, lo - r(lower - 0.25), r(upper + 0.25) - hi)
}

/// Steps of a ranked luminance range's table ([`luminance_ranks`]): the photo's luminance at
/// ranks 0, 1/64, … 1.
pub const RANK_STEPS: usize = 64;

/// Long edge (px) of the copy of the photo a ranked luminance range ranks against
/// ([`rank_copy`]): ranks come from the whole photo however much of it a render shows, and from a
/// small copy, so tiny specks don't count.
pub const RANK_EDGE: usize = 256;

/// A copy of `img` at most [`RANK_EDGE`] px long, each pixel the mean of up to 4 × 4 samples of
/// its cell.
pub fn rank_copy(img: &Rgb32f) -> Rgb32f {
    let (w, h) = (img.width, img.height);
    if w == 0 || h == 0 || img.data.len() < w * h {
        return Rgb32f::new(0, 0);
    }
    let k = (RANK_EDGE as f64 / w.max(h) as f64).min(1.0);
    let (sw, sh) = (((w as f64 * k).round() as usize).max(1), ((h as f64 * k).round() as usize).max(1));
    let mut out = Rgb32f::new(sw, sh);
    for (o, d) in out.data.iter_mut().enumerate() {
        let (x, y) = (o % sw, o / sw);
        let (x0, x1) = (x * w / sw, ((x + 1) * w / sw).max(x * w / sw + 1));
        let (y0, y1) = (y * h / sh, ((y + 1) * h / sh).max(y * h / sh + 1));
        let (xs, ys) = ((x1 - x0).min(4), (y1 - y0).min(4));
        let mut c = [0.0f32; 3];
        for j in 0..ys {
            let py = y0 + (2 * j + 1) * (y1 - y0) / (2 * ys);
            for i in 0..xs {
                let px = x0 + (2 * i + 1) * (x1 - x0) / (2 * xs);
                if let Some(p) = img.data.get(py * w + px) {
                    c = [c[0] + p[0], c[1] + p[1], c[2] + p[2]];
                }
            }
        }
        let n = (xs * ys) as f32;
        *d = c.map(|v| v / n);
    }
    out
}

/// The table a ranked luminance range selects with: the log luminance ([`crate::local::log_lum`])
/// of `img` (a [`rank_copy`]) at ranks 0, 1/[`RANK_STEPS`], … 1.
pub fn luminance_ranks(img: &Rgb32f) -> Vec<f32> {
    let mut l: Vec<f32> = img.data.iter().map(|c| crate::local::log_lum(*c)).collect();
    if l.is_empty() {
        return vec![0.0; RANK_STEPS + 1];
    }
    l.sort_by(f32::total_cmp);
    let last = l.len() - 1;
    (0..=RANK_STEPS).map(|i| l[i * last / RANK_STEPS]).collect()
}

/// The rank (0..1: the share of the photo darker) of log luminance `l` in table `ranks`
/// ([`luminance_ranks`]), linear between its steps (CPU here, `mask.wgsl` kind 2 alike).
#[inline]
pub fn rank_of(ranks: &[f32], l: f32) -> f32 {
    let n = ranks.len();
    match ranks.first() {
        Some(&first) if n > 1 && l > first => {}
        _ => return 0.0,
    }
    for i in 1..n {
        let (a, b) = (ranks[i - 1], ranks[i]);
        if b >= l {
            return ((i - 1) as f32 + (l - a) / (b - a).max(1e-12)) / (n - 1) as f32;
        }
    }
    1.0
}

/// A ranked luminance range picked at rank `r` (a point) or over ranks `r`..`u` (an area): fully
/// selected 0.1 either side of a point (an area: from its darkest to its lightest), fading out
/// over 0.25 more; a bound within 0.15 of an end goes to that end, unfeathered (so a dark pick
/// takes in everything darker). As `(lo, hi, lo_feather, hi_feather)`.
pub fn picked_ranked_range(r: f64, u: Option<f64>) -> (f64, f64, f64, f64) {
    let (lower, upper) = match u {
        Some(u) => (r.min(u), r.max(u)),
        None => (r - 0.1, r + 0.1),
    };
    let lo = if lower <= 0.15 { 0.0 } else { lower.min(1.0) };
    let hi = if upper >= 0.85 { 1.0 } else { upper.max(0.0) };
    (lo, hi, lo.min(0.25), (1.0 - hi).min(0.25))
}

/// The reference brush's build-up at flow 100: `1 - exp(-SPREAD_DENSITY)` of the way at the
/// stroke's core, normalized to full there (measured: flow 50 reaches 0.38, flow 17 0.07).
const SPREAD_DENSITY: f32 = 4.5;

/// `BrushDabs::fade` for feather `f` (0..1): the core (full cover, in radii) and the width of
/// the Gaussian edge beyond it, as the reference's brush paints a straight stroke (measured over
/// our test photos, 2026-10-13): feather 0 a hard edge at the radius (one pixel soft), 0.43 full
/// to 0.65 r then a 0.43 r Gaussian, 1 a Gaussian from the centre line (e^-u²).
pub fn spread_fade(f: f64, r: f64) -> (f32, f32) {
    let f = f.clamp(0.0, 1.0);
    let core = (1.0 - f * (0.68 + 0.32 * f)).max(0.0);
    (core as f32, f.max(1.0 / r.max(1.0)) as f32)
}

/// How far past the core [`spread_cover`] reaches (it's under 0.002 beyond), in Gaussian widths.
pub const SPREAD_REACH: f32 = 2.5;

/// A pixel's cover from a dab `u` radii away: full in the core, a Gaussian beyond it.
#[inline]
pub fn spread_cover(u: f32, fade: (f32, f32)) -> f32 {
    let t = ((u - fade.0) / fade.1).max(0.0);
    if t >= SPREAD_REACH { 0.0 } else { (-t * t).exp() }
}

/// `BrushDabs::strength` for flow `f` (0..1): how far one stroke builds up.
pub fn spread_strength(f: f64) -> f32 {
    let f = f.clamp(0.0, 1.0);
    (((4.28 * f).exp() - 1.0) / (4.28f64.exp() - 1.0)) as f32 * SPREAD_DENSITY
}

/// How the soft brush ([`BrushStroke::spread`](lightcraft_develop::BrushStroke)) paints a stroke: a pixel
/// `d` from the nearest dab is covered by [`spread_cover`]`(d / r, fade)`, and the stroke takes
/// `(1 - exp(-strength · cover)) / norm`.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Spread {
    pub fade: (f32, f32),
    pub strength: f32,
    pub norm: f32,
}

impl Spread {
    /// For feather and flow `0..1` and a brush of radius `r` pixels.
    pub fn new(feather: f64, flow: f64, r: f64) -> Spread {
        Spread { fade: spread_fade(feather, r), strength: spread_strength(flow), norm: 1.0 - (-SPREAD_DENSITY).exp() }
    }

    /// How far a dab of radius `r` reaches (past the radius, up to the fade's end).
    pub fn reach(&self, r: f64) -> f64 {
        r * f64::from(self.fade.0 + SPREAD_REACH * self.fade.1)
    }

    /// What a stroke lays where its nearest dab covers `cover`, up to its density.
    pub fn build(&self, cover: f32, density: f32) -> f32 {
        ((1.0 - (-self.strength * cover).exp()) / self.norm).min(density)
    }
}
