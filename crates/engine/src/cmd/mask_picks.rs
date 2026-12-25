//! The colours and tones of a mask's ranges picked in the photo, as the phone app's masks take them: from a point or an
//! area, for ranges by hue first and by rank too ([`lightcraft_pipeline::picked_color`] and its neighbours).

use super::masks::{find, mask_id, masks_edit};
use super::*;
use lightcraft_develop::MaskShape;
use lightcraft_geom::Point;
use serde_json::json;

/// Where a range picker samples: point `x`, `y`, or the area with corners `x0`, `y0` and `x1`, `y1`.
fn picked_points(p: &Value, c: &str) -> Result<(Point, Option<Point>)> {
    if p.get("x0").is_some() {
        let n = |k| super::f64_req(p, k, c);
        return Ok((Point::new(n("x0")?, n("y0")?), Some(Point::new(n("x1")?, n("y1")?))));
    }
    Ok((Point::new(super::f64_req(p, "x", c)?, super::f64_req(p, "y", c)?), None))
}

/// Whether component `comp` of mask `mid` (its first colour range) goes by hue first.
fn hue_first(s: &Session, mid: u32, comp: Option<usize>) -> bool {
    let d = s.active().and_then(|id| s.develop_of(id));
    d.as_ref().and_then(|d| d.masks.iter().find(|m| m.id == mid)).is_some_and(|m| {
        let k = comp.or_else(|| m.components.iter().position(|x| matches!(x.shape, MaskShape::ColorRange { .. })));
        k.and_then(|k| m.components.get(k)).is_some_and(|x| matches!(x.shape, MaskShape::ColorRange { hue_first: true, .. }))
    })
}

/// Whether `mask.sampleColor` with `p` is [`sample_color`]'s: an area given by its corners, or a range by hue first.
pub(super) fn picks_colour(s: &Session, p: &Value, mid: u32, comp: Option<usize>) -> bool {
    p.get("x0").is_some() || hue_first(s, mid, comp)
}

/// The colour range of mask `mid` samples the colour at a point, or takes an area's colours instead of its samples.
pub(super) fn sample_color(s: &mut Session, p: &Value, mid: u32, comp: Option<usize>) -> Result<Value> {
    let c = "mask.sampleColor";
    let (a, b) = picked_points(p, c)?;
    let add = b.is_none() && p.get("add").and_then(Value::as_bool).unwrap_or(false);
    let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
    let src = s.source_now(id, crate::media::SourceLevel::Thumb).map_err(|e| bad(c, e))?;
    let info = s.source_info(id);
    let d = s.develop_of(id).unwrap_or_default();
    // a hue-first range keeps its colours as they are (not toned down)
    let hue_first = hue_first(s, mid, comp);
    let req = lightcraft_pipeline::RenderRequest::fit(384, 384);
    let (lab, boxed) = match b {
        None => {
            let lab = lightcraft_pipeline::picked_color(&src, &info, &d, &req, a, hue_first).ok_or_else(|| bad(c, "the point is outside the photo"))?;
            (Some(lab), None)
        }
        Some(b) => {
            let area =
                lightcraft_pipeline::picked_color_area(&src, &info, &d, &req, a, b, hue_first).ok_or_else(|| bad(c, "the area is outside the photo"))?;
            (None, Some(area))
        }
    };
    let mut out = json!({});
    masks_edit(s, c, "Color Range", |masks, _| {
        let i = find(masks, mid, c)?;
        let k = comp
            .or_else(|| masks[i].components.iter().position(|x| matches!(x.shape, MaskShape::ColorRange { .. })))
            .ok_or_else(|| bad(c, "the mask has no colour range"))?;
        let Some(MaskShape::ColorRange { samples, area, picked, .. }) = masks[i].components.get_mut(k).map(|x| &mut x.shape) else {
            return Err(bad(c, "not a colour range component"));
        };
        if !add {
            samples.clear();
        }
        *area = boxed;
        if let Some(lab) = lab
            && samples.len() < 5
        {
            samples.push(lab);
        }
        *picked = [Some(a), b].into_iter().flatten().collect();
        out = json!({"samples": samples, "area": area});
        Ok(())
    })?;
    Ok(out)
}

pub fn specs() -> Vec<CommandSpec> {
    vec![
        cmd!(
            "mask.sampleLuminance",
            "Sample Mask Luminance",
            [],
            None,
            "{x, y: normalized image point} or {x0, y0, x1, y1: an area's corners}, id?, component? — the luminance range of the selected mask (its first luminance-range component) takes the lightness there (a ranked range: the rank in the photo): fully selected 0.1 either side of a point (an area: from its darkest to its lightest), fading out over 0.25 more (ranked: a bound within 0.15 of an end goes to it) → {lo, hi, lo_feather, hi_feather}",
            has_active,
            |s, p| {
                let c = "mask.sampleLuminance";
                let (a, b) = picked_points(p, c)?;
                let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
                let src = s.source_now(id, crate::media::SourceLevel::Thumb).map_err(|e| bad(c, e))?;
                let info = s.source_info(id);
                let d = s.develop_of(id).unwrap_or_default();
                let mid = mask_id(p, s.active_mask, c)?;
                let comp = p.get("component").and_then(Value::as_u64).map(|v| v as usize);
                let ranked = d.masks.iter().find(|m| m.id == mid).is_some_and(|m| {
                    let k = comp.or_else(|| m.components.iter().position(|x| matches!(x.shape, MaskShape::LuminanceRange { .. })));
                    k.and_then(|k| m.components.get(k)).is_some_and(|x| matches!(x.shape, MaskShape::LuminanceRange { ranked: true, .. }))
                });
                let req = lightcraft_pipeline::RenderRequest::fit(384, 384);
                let (l, u) = lightcraft_pipeline::picked_luminance(&src, &info, &d, &req, a, b, ranked).ok_or_else(|| bad(c, "outside the photo"))?;
                let range = if ranked {
                    lightcraft_pipeline::masks::picked_ranked_range(l, u)
                } else {
                    lightcraft_pipeline::masks::picked_luminance_range(l, u)
                };
                masks_edit(s, c, "Luminance Range", |masks, _| {
                    let i = find(masks, mid, c)?;
                    let k = comp
                        .or_else(|| masks[i].components.iter().position(|x| matches!(x.shape, MaskShape::LuminanceRange { .. })))
                        .ok_or_else(|| bad(c, "the mask has no luminance range"))?;
                    let Some(MaskShape::LuminanceRange { lo, hi, lo_feather, hi_feather, picked, .. }) =
                        masks[i].components.get_mut(k).map(|x| &mut x.shape)
                    else {
                        return Err(bad(c, "not a luminance range component"));
                    };
                    (*lo, *hi, *lo_feather, *hi_feather) = range;
                    *picked = [Some(a), b].into_iter().flatten().collect();
                    Ok(())
                })?;
                let (lo, hi, lo_feather, hi_feather) = range;
                Ok(json!({"lo": lo, "hi": hi, "lo_feather": lo_feather, "hi_feather": hi_feather}))
            }
        ),
    ]
}
