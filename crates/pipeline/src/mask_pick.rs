//! The phone app's mask pickers: the colours or the brightness a range mask takes from a point or an
//! area of the photo, and the table ranked luminance ranges select with. The desktop's own colour
//! picker is [`crate::color_range_sample`].

use std::sync::{Arc, Mutex};

use lightcraft_develop::{DevelopSettings, MaskShape};
use lightcraft_geom::Point;
use lightcraft_raster::Rgb32f;

use crate::{RenderRequest, SourceInfo, hash_of, local, masks, with_select_image};

/// Whether any of `s`'s masks selects by rank in the photo ([`luminance_ranks`]).
pub(crate) fn wants_ranks(s: &DevelopSettings) -> bool {
    s.masks.iter().flat_map(|m| &m.components).any(|c| matches!(c.shape, MaskShape::LuminanceRange { ranked: true, .. }))
}

/// Give the ranked luminance ranges of `s` the photo's table.
pub(crate) fn set_ranks(s: &mut DevelopSettings, table: &Arc<Vec<f32>>) {
    for c in s.masks.iter_mut().flat_map(|m| m.components.iter_mut()) {
        if let MaskShape::LuminanceRange { ranked: true, ranks, .. } = &mut c.shape {
            *ranks = Some(table.clone());
        }
    }
}

/// The last few [`luminance_ranks`] tables, by source and white balance.
static RANK_TABLES: Mutex<Vec<(u64, Arc<Vec<f32>>)>> = Mutex::new(Vec::new());

/// The table ranked luminance ranges select with ([`masks::luminance_ranks`]): from a small copy
/// of the whole of `src`, white-balanced for `s` (the scene-linear stage's luminance, before
/// exposure). Kept for the last few sources.
pub fn luminance_ranks(src: &Rgb32f, info: &SourceInfo, s: &DevelopSettings) -> Arc<Vec<f32>> {
    let (t, tint) = local::effective_wb(info, s);
    // a source is known by its size and a scatter of its pixels
    let n = src.data.len();
    let probe: Vec<u32> = (0..64).filter_map(|i| src.data.get(i * n / 64)).flat_map(|c| c.map(f32::to_bits)).collect();
    let key = hash_of((src.width, src.height, probe, [t, tint, info.as_shot_temp, info.as_shot_tint].map(f64::to_bits), info.raw, info.relative_wb));
    if let Some(hit) = RANK_TABLES.lock().ok().and_then(|c| c.iter().find(|(k, _)| *k == key).map(|(_, t)| t.clone())) {
        return hit;
    }
    let mut small = masks::rank_copy(src);
    local::white_balance(&mut small, info, s);
    let table = Arc::new(masks::luminance_ranks(&small));
    if let Ok(mut c) = RANK_TABLES.lock() {
        c.retain(|(k, _)| *k != key);
        c.push((key, table.clone()));
        let extra = c.len().saturating_sub(4);
        c.drain(..extra);
    }
    table
}

/// The exposed scene colours a range mask's picker takes at normalized image point `a` (3 × 3
/// pixels round it) or over the area with corners `a` and `b`, from a render fitting `req`. `None`
/// when the point (or the whole area) is outside the image.
fn picked_colours(src: &Rgb32f, info: &SourceInfo, s: &DevelopSettings, req: &RenderRequest, a: Point, b: Option<Point>) -> Option<Vec<[f32; 3]>> {
    with_select_image(src, info, s, req, |plan, img, gain| {
        let to_out = plan.frame.norm_to_out(plan.w, plan.h);
        let (pa, pb) = (to_out.apply(a), to_out.apply(b.unwrap_or(a)));
        let (w, h) = (plan.w as i64, plan.h as i64);
        let (x0, y0) = (pa.x.min(pb.x).floor() as i64, pa.y.min(pb.y).floor() as i64);
        let (x1, y1) = (pa.x.max(pb.x).floor() as i64, pa.y.max(pb.y).floor() as i64);
        if b.is_none() && (x0 < 0 || y0 < 0 || x0 >= w || y0 >= h) {
            return None;
        }
        // a point: the 3 × 3 pixels round it
        let grow = i64::from(b.is_none());
        let (x0, y0, x1, y1) = ((x0 - grow).max(0), (y0 - grow).max(0), (x1 + grow).min(w - 1), (y1 + grow).min(h - 1));
        if x0 > x1 || y0 > y1 {
            return None;
        }
        Some((y0..=y1).flat_map(|y| (x0..=x1).map(move |x| (x, y))).map(|(x, y)| img.get(x as usize, y as usize).map(|v| v * gain)).collect())
    })
}

/// The value `q` (0..1) of the way through sorted `v`.
fn quantile(v: &mut [f64], q: f64) -> f64 {
    v.sort_by(f64::total_cmp);
    let i = ((v.len().saturating_sub(1)) as f64 * q).round() as usize;
    v.get(i).copied().unwrap_or_default()
}

/// OkLab of an exposed scene colour as a colour range compares it: toned down
/// ([`masks::tonemap_for_select`]) unless it selects `hue_first`.
fn range_lab(c: [f32; 3], hue_first: bool) -> [f32; 3] {
    lightcraft_color::perceptual::oklab_from_2020(if hue_first { c } else { masks::tonemap_for_select(c) })
}

/// The colour a colour-range mask would sample at normalized image point `p` (OkLab of the
/// exposed scene colours, as [`MaskShape::ColorRange`](lightcraft_develop::MaskShape) compares
/// them, `hue_first` or not), averaged over 3 × 3 pixels of a render fitting `req`. `None`
/// outside the image.
pub fn picked_color(src: &Rgb32f, info: &SourceInfo, s: &DevelopSettings, req: &RenderRequest, p: Point, hue_first: bool) -> Option<[f64; 3]> {
    let px = picked_colours(src, info, s, req, p, None)?;
    let mut acc = [0f64; 3];
    for c in &px {
        let lab = range_lab(*c, hue_first);
        for k in 0..3 {
            acc[k] += lab[k] as f64;
        }
    }
    Some(acc.map(|v| v / px.len() as f64))
}

/// The colours a colour-range mask takes from the area with normalized corners `a` and `b`: the
/// OkLab box they span (each of L, a, b from its 5th to its 95th percentile, so a stray pixel
/// doesn't widen it). `None` when the area is outside the image.
pub fn picked_color_area(
    src: &Rgb32f,
    info: &SourceInfo,
    s: &DevelopSettings,
    req: &RenderRequest,
    a: Point,
    b: Point,
    hue_first: bool,
) -> Option<[[f64; 3]; 2]> {
    let px = picked_colours(src, info, s, req, a, Some(b))?;
    let labs: Vec<[f32; 3]> = px.iter().map(|c| range_lab(*c, hue_first)).collect();
    let mut lo = [0f64; 3];
    let mut hi = [0f64; 3];
    for k in 0..3 {
        let mut v: Vec<f64> = labs.iter().map(|l| f64::from(l[k])).collect();
        lo[k] = quantile(&mut v, 0.05);
        hi[k] = quantile(&mut v, 0.95);
    }
    Some([lo, hi])
}

/// The lightness (0..1, as [`masks::lightness_from_range`] shows a luminance range) a luminance
/// range mask's picker takes at normalized point `a` (3 × 3 pixels averaged), or over the area
/// with corners `a` and `b` (its darkest and lightest: the 5th and 95th percentiles). `ranked`:
/// ranks in the photo instead ([`luminance_ranks`]).
pub fn picked_luminance(
    src: &Rgb32f,
    info: &SourceInfo,
    s: &DevelopSettings,
    req: &RenderRequest,
    a: Point,
    b: Option<Point>,
    ranked: bool,
) -> Option<(f64, Option<f64>)> {
    let px = picked_colours(src, info, s, req, a, b)?;
    let table = ranked.then(|| luminance_ranks(src, info, s));
    // (the picked colours are exposed; ranks are taken before exposure)
    let ev = s.light.exposure as f32;
    let mut l: Vec<f64> = px
        .iter()
        .map(|c| match &table {
            Some(t) => f64::from(masks::rank_of(t, local::log_lum(*c) - ev)),
            None => masks::lightness_from_range(f64::from((local::log_lum(*c) + 8.0) / 12.0)),
        })
        .collect();
    if b.is_none() {
        return Some((l.iter().sum::<f64>() / l.len() as f64, None));
    }
    Some((quantile(&mut l, 0.05), Some(quantile(&mut l, 0.95))))
}
