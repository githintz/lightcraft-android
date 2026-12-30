//! What Glow and Halation leave clear, changed by hand ("Change" beside Keep subject clear): things tapped to add them or
//! leave them out, what was painted, and the subject looked for again. Each is one step.

use lightcraft_develop::{BrushStroke, Mask, MaskComponent, MaskOp, MaskShape, SegMask, clear_area};
use lightcraft_geom::Point;
use serde_json::{Value, json};

use super::{CommandSpec, bad, cmd, f64_req, has_active};
use crate::{Result, Session};

const LABEL: &str = "Keep subject clear";
/// The most parts it can have.
const MOST: usize = 64;

/// `f` on the area of the active photo (what was found so far, when nothing was changed yet).
fn change(s: &mut Session, c: &str, f: impl FnOnce(&mut Vec<MaskComponent>) -> Result<()>) -> Result<Value> {
    let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
    let mut parts = s.clear_area_of(id).map(|a| a.components).unwrap_or_default();
    f(&mut parts)?;
    if parts.len() > MOST {
        return Err(bad(c, "too many parts"));
    }
    let mut d = (*s.develop_of(id).unwrap_or_default()).clone();
    let area = clear_area::area(parts);
    if d.glow_clear != area {
        d.glow_clear = area;
        s.set_develop(id, d, LABEL)?;
    }
    Ok(json!({}))
}

fn seg(p: &Value, c: &str) -> Result<SegMask> {
    serde_json::from_value(p.get("seg").cloned().unwrap_or(Value::Null)).map_err(|e| bad(c, format!("seg: {e}")))
}

fn op(p: &Value) -> MaskOp {
    if p.get("leaveOut").and_then(Value::as_bool) == Some(true) { MaskOp::Subtract } else { MaskOp::Add }
}

fn part(op: MaskOp, shape: MaskShape) -> MaskComponent {
    MaskComponent { name: None, op, invert: false, hidden: false, shape }
}

/// The thing at a point put to what stays clear, or left out of it.
fn tap(s: &mut Session, p: &Value) -> Result<Value> {
    let c = "glow.clearTap";
    let at = Point::new(f64_req(p, "x", c)?, f64_req(p, "y", c)?);
    let seg = seg(p, c)?;
    let shape = MaskShape::Object { hint: vec![at], exclude: Vec::new(), seg: Some(seg), detail: Vec::new(), edge: 0.0 };
    change(s, c, |parts| {
        parts.push(part(op(p), shape));
        Ok(())
    })
}

fn paint(s: &mut Session, p: &Value) -> Result<Value> {
    let c = "glow.clearPaint";
    let points: Vec<(f64, f64)> = serde_json::from_value(p.get("points").cloned().unwrap_or(Value::Null)).map_err(|e| bad(c, format!("points: {e}")))?;
    let points: Vec<Point> = points.into_iter().filter(|q| q.0.is_finite() && q.1.is_finite()).map(|q| Point::new(q.0, q.1)).collect();
    if points.is_empty() {
        return Err(bad(c, "no points"));
    }
    let of = |k: &str, or: f64, max: f64| p.get(k).and_then(Value::as_f64).unwrap_or(or).clamp(0.0, max);
    let stroke = BrushStroke {
        points,
        size: of("size", 0.03, 1.0).max(0.001),
        feather: of("feather", 50.0, 100.0),
        flow: 100.0,
        density: 100.0,
        erase: false,
        auto_mask: false,
        spread: true,
        pressure: Vec::new(),
    };
    let op = op(p);
    change(s, c, |parts| {
        // strokes one after the other are one part
        if let Some(MaskComponent { op: last, hidden: false, shape: MaskShape::Brush { strokes }, .. }) = parts.last_mut()
            && *last == op
        {
            strokes.push(stroke);
        } else {
            parts.push(part(op, MaskShape::Brush { strokes: vec![stroke] }));
        }
        Ok(())
    })
}

pub fn specs() -> Vec<CommandSpec> {
    vec![
        cmd!("glow.clearTap", "Keep Clear of Glow", [], None, "{x, y: on the photo, seg: the thing there, leaveOut?: bool}: it stays clear of Glow and Halation, or doesn't", has_active, tap),
        cmd!(
            "glow.clearToggle",
            "Keep Part Clear",
            [],
            None,
            "{part: index}: a part of what stays clear counts, or doesn't",
            has_active,
            |s, p| {
                let c = "glow.clearToggle";
                let i = p.get("part").and_then(Value::as_u64).and_then(|i| usize::try_from(i).ok()).ok_or_else(|| bad(c, "missing part"))?;
                change(s, c, |parts| {
                    let part = parts.get_mut(i).ok_or_else(|| bad(c, "no such part"))?;
                    part.hidden = !part.hidden;
                    Ok(())
                })
            }
        ),
        cmd!("glow.clearPaint", "Paint What Stays Clear", [], None, "{points: [[x, y]] on the photo, size?: radius as a share of its long edge, feather?: 0..100, leaveOut?: bool}", has_active, paint),
        cmd!(
            "glow.clearFound",
            "Find What Stays Clear",
            [],
            None,
            "{seg: the subject}: what stays clear is the subject and nothing else; kept for the photo as its subject",
            has_active,
            |s, p| {
                let c = "glow.clearFound";
                let seg = seg(p, c)?;
                let id = s.active().ok_or_else(|| bad(c, "no active photo"))?;
                s.set_ai_selection(id, "subject", seg.clone());
                change(s, c, |parts| {
                    *parts = if seg.shows() { vec![clear_area::subject(Some(seg))] } else { Vec::new() };
                    Ok(())
                })
            }
        ),
    ]
}

/// A part of what stays clear, as the page that changes it shows it.
#[derive(Clone, Debug, PartialEq)]
pub struct ClearPart {
    /// Its number for `glow.clearToggle`.
    pub part: usize,
    /// Where its mark goes: well inside of it.
    pub at: Point,
    /// Whether it stays clear.
    pub clear: bool,
}

/// Side of the grid the area is looked at on.
const LOOK: usize = 128;

/// `m` over the whole photo, on [`LOOK`] places along its long edge.
fn look(s: &Session, id: crate::PhotoId, m: &Mask) -> Option<lightcraft_raster::Plane> {
    let d = s.develop_of(id)?;
    // (the photo as its selections have it: turned, and nothing else)
    let plain = lightcraft_develop::DevelopSettings { orientation: d.orientation, ..Default::default() };
    let p = s.catalog.photo(id)?;
    let frame = lightcraft_pipeline::geometry::Frame::new(p.width.max(1) as usize, p.height.max(1) as usize, &plain, false);
    let (w, h) = frame.fit(LOOK, LOOK);
    let guide = lightcraft_raster::Image { width: w, height: h, data: vec![[0.18f32; 3]; w * h] };
    Some(lightcraft_pipeline::masks::evaluate_one(m, &frame, w, h, &guide, &lightcraft_raster::Plane::new(w, h), 0.0, None))
}

impl Session {
    /// The parts of what stays clear of Glow and Halation on photo `id` that can be taken away or back (what was painted
    /// is painted over instead), and whether anything stays clear. `None` while nobody looked for the subject.
    pub fn clear_parts_of(&self, id: crate::PhotoId) -> Option<(Vec<ClearPart>, bool)> {
        let area = self.clear_area_of(id)?;
        let any = clear_area::standing(&area).and_then(|m| look(self, id, &m)).is_some_and(|p| p.data.iter().filter(|v| **v > 0.5).count() * 1000 >= p.data.len());
        let mut parts = Vec::new();
        for (i, c) in area.components.iter().enumerate() {
            let at = match &c.shape {
                MaskShape::Brush { .. } => None,
                MaskShape::Object { hint, .. } => hint.first().copied(),
                _ => look(self, id, &Mask { components: vec![MaskComponent { hidden: false, op: MaskOp::Add, ..c.clone() }], ..area.clone() }).and_then(|p| middle(&p)),
            };
            if let Some(at) = at {
                parts.push(ClearPart { part: i, at, clear: (c.op == MaskOp::Add) != c.hidden });
            }
        }
        Some((parts, any))
    }

    /// Whether the place `at` of photo `id` stays clear of Glow and Halation.
    pub fn stays_clear(&self, id: crate::PhotoId, at: Point) -> bool {
        let look = || look(self, id, &clear_area::standing(&self.clear_area_of(id)?)?);
        let on = |v: f64, n: usize| ((v.clamp(0.0, 1.0) * n as f64) as usize).min(n.saturating_sub(1));
        look().is_some_and(|p| p.data.get(on(at.y, p.height) * p.width + on(at.x, p.width)).is_some_and(|v| *v > 0.5))
    }
}

/// The place farthest inside of what `p` selects.
fn middle(p: &lightcraft_raster::Plane) -> Option<Point> {
    let soft = lightcraft_raster::blur::gaussian(p, LOOK as f32 / 16.0);
    let (i, v) = soft.data.iter().enumerate().filter(|(i, _)| p.data[*i] > 0.5).max_by(|a, b| a.1.total_cmp(b.1))?;
    (*v > 0.0).then(|| Point::new(((i % p.width) as f64 + 0.5) / p.width as f64, ((i / p.width) as f64 + 0.5) / p.height as f64))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::PhotoId;

    /// A box of the photo as something found on it.
    fn boxed(x: (f64, f64), y: (f64, f64)) -> SegMask {
        let n = 64;
        let on = |i: usize, r: (f64, f64)| (r.0..r.1).contains(&((i as f64 + 0.5) / n as f64));
        SegMask::from_logits(n, &(0..n * n).map(|i| if on(i % n, x) && on(i / n, y) { 9.0 } else { -9.0 }).collect::<Vec<f32>>())
    }

    fn set(s: &mut Session, control: &str, value: f64) {
        s.execute("develop.set", &json!({"control": control, "value": value})).unwrap();
    }

    fn start() -> (Session, Vec<PhotoId>) {
        let mut s = Session::with_demo();
        let ids: Vec<PhotoId> = s.visible().iter().copied().take(3).collect();
        s.execute("library.select", &json!({"ids": [ids[0].0]})).unwrap();
        set(&mut s, "effects.glow", 40.0);
        (s, ids)
    }

    fn area(s: &Session, id: PhotoId) -> Vec<MaskComponent> {
        s.develop_of(id).and_then(|d| d.glow_clear.clone()).map(|a| a.components).unwrap_or_default()
    }

    #[test]
    fn the_slider_takes_the_subject_found_and_leaves_no_trace_at_0() {
        let (mut s, ids) = start();
        let id = ids[0];
        assert_eq!(s.clear_parts_of(id), None, "nobody looked");
        let seen = s.segment_input_job(id, 64).unwrap();
        assert_eq!(seen.settings.effects.glow, 0.0, "the finder sees things without the light over them");
        let body = boxed((0.2, 0.5), (0.3, 1.0));
        assert!(s.set_ai_selection(id, "subject", body.clone()));
        assert!(area(&s, id).is_empty(), "the edit is as it was");
        let (parts, any) = s.clear_parts_of(id).unwrap();
        assert!(any && parts.len() == 1 && parts[0].clear);
        assert!((parts[0].at.x - 0.35).abs() < 0.06 && parts[0].at.y > 0.4, "{parts:?}");
        assert!(s.stays_clear(id, Point::new(0.35, 0.8)) && !s.stays_clear(id, Point::new(0.8, 0.8)));
        // in a drag and after it, as one step
        s.execute("develop.beginInteraction", &json!({"label": "Keep subject clear"})).unwrap();
        set(&mut s, "effects.clear", 30.0);
        assert_eq!(area(&s, id), [clear_area::subject(Some(body.clone()))]);
        set(&mut s, "effects.clear", 70.0);
        s.execute("develop.endInteraction", &json!({})).unwrap();
        assert_eq!((area(&s, id).len(), s.develop_of(id).unwrap().effects.clear), (1, 70.0));
        s.execute("edit.undo", &json!({})).unwrap();
        assert_eq!((area(&s, id).len(), s.develop_of(id).unwrap().effects.clear), (0, 0.0));
        s.execute("edit.redo", &json!({})).unwrap();
        set(&mut s, "effects.clear", 0.0);
        assert!(area(&s, id).is_empty());
        // nobody there
        s.set_ai_selection(id, "subject", boxed((0.0, 0.0), (0.0, 0.0)));
        set(&mut s, "effects.clear", 50.0);
        assert!(area(&s, id).is_empty());
        assert_eq!(s.clear_parts_of(id), Some((Vec::new(), false)));
    }

    #[test]
    fn things_are_added_left_out_and_taken_back() {
        let (mut s, ids) = start();
        let id = ids[0];
        s.set_ai_selection(id, "subject", boxed((0.2, 0.5), (0.3, 1.0)));
        // also with the slider at 0: the choice waits for it
        s.execute("glow.clearTap", &json!({"x": 0.8, "y": 0.8, "seg": boxed((0.7, 0.9), (0.7, 0.9))})).unwrap();
        s.execute("glow.clearTap", &json!({"x": 0.3, "y": 0.4, "seg": boxed((0.2, 0.5), (0.3, 0.5)), "leaveOut": true})).unwrap();
        let clear = |s: &Session| s.clear_parts_of(id).unwrap().0.iter().map(|p| p.clear).collect::<Vec<_>>();
        assert_eq!(clear(&s), [true, true, false]);
        assert!(s.stays_clear(id, Point::new(0.8, 0.8)) && !s.stays_clear(id, Point::new(0.35, 0.4)) && s.stays_clear(id, Point::new(0.35, 0.8)));
        s.execute("glow.clearToggle", &json!({"part": 2})).unwrap();
        s.execute("glow.clearToggle", &json!({"part": 0})).unwrap();
        assert_eq!(clear(&s), [false, true, true]);
        assert!(!s.stays_clear(id, Point::new(0.35, 0.8)), "the subject itself was taken away");
        s.execute("glow.clearPaint", &json!({"points": [[0.1, 0.1], [0.2, 0.1]], "size": 0.05})).unwrap();
        s.execute("glow.clearPaint", &json!({"points": [[0.3, 0.1]], "size": 0.05})).unwrap();
        s.execute("glow.clearPaint", &json!({"points": [[0.1, 0.1]], "size": 0.02, "leaveOut": true})).unwrap();
        assert_eq!(area(&s, id).len(), 5, "strokes of one kind are one part");
        assert!(s.stays_clear(id, Point::new(0.3, 0.1)) && !s.stays_clear(id, Point::new(0.1, 0.1)));
        assert_eq!(clear(&s).len(), 3, "what is painted has no mark");
        set(&mut s, "effects.clear", 60.0);
        assert_eq!(area(&s, id).len(), 5);
        // looked for again: the subject and nothing else
        let again = boxed((0.4, 0.6), (0.2, 0.9));
        s.execute("glow.clearFound", &json!({"seg": again})).unwrap();
        assert_eq!(area(&s, id), [clear_area::subject(Some(again))]);
        for (cmd, p) in [("glow.clearTap", json!({"x": 0.1, "y": 0.1})), ("glow.clearToggle", json!({"part": 9})), ("glow.clearPaint", json!({"points": []})), ("glow.clearFound", json!({}))] {
            assert!(s.execute(cmd, &p).is_err(), "{cmd}");
        }
    }

    #[test]
    fn pasted_or_in_a_preset_it_is_the_subject_of_each_photo() {
        let (mut s, ids) = start();
        let mine = boxed((0.2, 0.5), (0.3, 1.0));
        s.set_ai_selection(ids[0], "subject", mine);
        set(&mut s, "effects.clear", 80.0);
        s.execute("glow.clearTap", &json!({"x": 0.8, "y": 0.8, "seg": boxed((0.7, 0.9), (0.7, 0.9))})).unwrap();
        s.execute("develop.copy", &json!({"groups": ["effects"]})).unwrap();
        assert_eq!(crate::ai_selections::wanted(s.clipboard.as_ref().unwrap()), ["subject"]);
        let theirs = boxed((0.6, 0.9), (0.1, 0.8));
        s.set_ai_selection(ids[1], "subject", theirs.clone());
        s.execute("develop.paste", &json!({"ids": [ids[1].0, ids[2].0], "anew": true})).unwrap();
        assert_eq!(s.develop_of(ids[1]).unwrap().effects.clear, 80.0);
        assert_eq!(area(&s, ids[1]).iter().map(|c| &c.shape).collect::<Vec<_>>(), [&clear_area::subject(Some(theirs.clone())).shape], "not what was tapped elsewhere");
        // nobody looked there yet: never the first photo's shape, and found as soon as it is
        assert!(area(&s, ids[2]).iter().all(|c| matches!(&c.shape, MaskShape::Prompt { seg: None, .. })));
        assert_eq!(s.clear_parts_of(ids[2]), None);
        s.execute("library.select", &json!({"ids": [ids[2].0]})).unwrap();
        s.execute("glow.clearFound", &json!({"seg": theirs})).unwrap();
        assert!(s.stays_clear(ids[2], Point::new(0.75, 0.5)));
        // a preset has no shape of its own
        s.execute("library.select", &json!({"ids": [ids[0].0]})).unwrap();
        let p = s.execute("preset.create", &json!({"name": "Neon", "group": "G", "groups": ["effects"]})).unwrap()["id"].as_str().unwrap().to_string();
        let settings = s.presets.iter().find(|x| x.id == p).unwrap().settings.clone();
        assert!(!settings.to_string().contains("\"data\""), "{settings}");
        assert_eq!(crate::ai_selections::wanted(&settings), ["subject"]);
        assert!(!crate::ai_selections::only_masks(&settings));
        s.execute("library.select", &json!({"ids": [ids[1].0]})).unwrap();
        s.execute("develop.reset", &json!({})).unwrap();
        assert!(area(&s, ids[1]).is_empty());
        s.execute("preset.apply", &json!({"id": p})).unwrap();
        assert!(s.stays_clear(ids[1], Point::new(0.75, 0.5)) && !area(&s, ids[1]).is_empty());
        // a paste without it takes it away
        s.execute("library.select", &json!({"ids": [ids[2].0]})).unwrap();
        s.execute("develop.reset", &json!({})).unwrap();
        s.execute("develop.copy", &json!({"groups": ["effects"]})).unwrap();
        s.execute("develop.paste", &json!({"ids": [ids[1].0], "anew": true})).unwrap();
        assert!(area(&s, ids[1]).is_empty() && s.develop_of(ids[1]).unwrap().effects.clear == 0.0);
    }

    #[test]
    fn it_turns_with_the_photo() {
        let (mut s, ids) = start();
        s.set_ai_selection(ids[0], "subject", boxed((0.0, 0.3), (0.0, 0.3)));
        set(&mut s, "effects.clear", 80.0);
        assert!(s.stays_clear(ids[0], Point::new(0.15, 0.15)));
        s.execute("photo.rotateRight", &json!({})).unwrap();
        assert!(s.stays_clear(ids[0], Point::new(0.85, 0.15)) && !s.stays_clear(ids[0], Point::new(0.15, 0.15)));
    }
}
