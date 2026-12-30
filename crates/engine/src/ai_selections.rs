//! AI selections worked out outside the engine (a phone's own small models), kept for each photo
//! while the session runs, and used by the presets that ask for them.
//!
//! A preset says *what* to select ("the subject", "the background", "the sky"), not where it is:
//! that differs from photo to photo. Where nothing found it, the pipeline falls back to a rough guess
//! ([`lightcraft_develop::MaskShape::Subject`]). An app that has a model of its own asks
//! [`wanted`] what a preset needs, works it out from [`Session::segment_input_job`], hands it over
//! with [`Session::set_ai_selection`], and every use of a preset on that photo — applying it, its
//! previews, an export with its look — has the real selection in it. The parts of a person
//! ([`crate::parts`]) are asked for in the same way ([`Session::set_ai_found`]); a mask of something that
//! isn't on the photo (no teeth to be seen) is left out.
//!
//! What Glow and Halation leave clear ([`lightcraft_develop::clear_area`]) is the subject too, unless it was chosen by
//! hand: it is found anew in the same way.
//!
//! Masks saved under a name are presets that hold nothing but masks ([`only_masks`]).

use std::borrow::Cow;

use lightcraft_catalog::PhotoId;
use lightcraft_develop::{DevelopSettings, Mask, MaskShape, Preset, SegMask, clear_area};
use serde_json::{Map, Value, json};

use crate::Session;
use crate::parts::{Part, Selected, Who};

/// What can be selected, besides the parts of a person ([`Part::kind`]). A background is everything but the subject.
pub const KINDS: [&str; 2] = ["subject", "sky"];

/// How many selections are kept (one is tens of kilobytes; a part of several people up to a few megabytes).
const KEEP: usize = 48;

/// Selections by photo, the latest last.
#[derive(Default)]
pub struct Selections(Vec<(PhotoId, &'static str, Selected)>);

impl Selections {
    fn get(&self, id: PhotoId, kind: &str) -> Option<&Selected> {
        self.0.iter().find(|(p, k, _)| *p == id && *k == kind).map(|(.., s)| s)
    }
}

/// `kind` as it is kept here: of [`KINDS`], or a person's part (one of several people is the main one elsewhere).
fn known(kind: &str) -> Option<&'static str> {
    KINDS.into_iter().find(|k| kind.trim().eq_ignore_ascii_case(k)).or_else(|| Part::of(kind).map(|(p, who)| p.kind(who)))
}

/// The selection a mask component's shape stands for, and whether it means everything else.
/// (A selection made by hand and saved in a preset is another photo's: it is wanted anew.)
fn kind_of(shape: &Value) -> Option<(&'static str, bool)> {
    match shape.get("kind")?.as_str()? {
        "subject" => Some(("subject", false)),
        "background" => Some(("subject", true)),
        "sky" => Some(("sky", false)),
        "prompt" => known(shape.get("text")?.as_str()?).map(|k| (k, false)),
        _ => None,
    }
}

fn components(settings: &Value) -> impl Iterator<Item = &Value> {
    let masks = settings.get("masks").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default();
    masks.iter().flat_map(|m| m.get("components").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default())
}

/// The parts of what stays clear of Glow and Halation, while its slider is on.
fn clear_parts(settings: &Value) -> Option<&[Value]> {
    let on = settings.pointer("/effects/clear").and_then(Value::as_f64).is_some_and(|v| v > 0.0);
    on.then(|| settings.get("glow_clear").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default())
}

/// What the masks in a preset's `settings` select by themselves: of [`KINDS`], and parts of a person.
pub fn wanted(settings: &Value) -> Vec<&'static str> {
    let clear = clear_parts(settings);
    let found = |c: &Value| c.get("shape").and_then(kind_of).map(|k| k.0);
    let mut have: Vec<&'static str> = components(settings).chain(clear.unwrap_or_default()).filter_map(found).collect();
    // (chosen by hand on another photo: elsewhere it is the subject)
    if clear.is_some_and(|c| !c.iter().any(|c| found(c).is_some())) {
        have.push("subject");
    }
    let parts = Part::all().flat_map(|p| [p.kind(Who::Everyone), p.kind(Who::Main)]);
    KINDS.into_iter().chain(parts).filter(|k| have.contains(k)).collect()
}

/// Whether a preset's `settings` are masks and nothing else: masks saved under a name.
pub fn only_masks(settings: &Value) -> bool {
    settings.as_object().is_some_and(|o| o.len() == 1) && components(settings).next().is_some()
}

/// Whether every selection in `settings` is found again on another photo (a brush stroke, a gradient or an
/// object that was tapped stays in its place).
pub fn finds_itself(settings: &Value) -> bool {
    let in_place = |c: &Value| match c["shape"]["kind"].as_str() {
        Some("brush" | "linear" | "radial") => true,
        Some("prompt" | "object") => kind_of(&c["shape"]).is_none(),
        _ => false,
    };
    !components(settings).any(in_place)
}

/// Only the masks `ids` of `settings`, to be saved: with `who`, their parts are looked for of everyone or of the main
/// person. `None` when there are none.
pub fn masks_to_save(settings: &Value, ids: &[u32], who: Option<Who>) -> Option<Value> {
    let masks: Vec<Value> = settings.get("masks")?.as_array()?.iter().filter(|m| m["id"].as_u64().is_some_and(|i| ids.iter().any(|id| u64::from(*id) == i))).cloned().collect();
    if masks.is_empty() {
        return None;
    }
    let mut out = json!({"masks": masks});
    if let Some(who) = who {
        each_component(&mut out, |c, _| {
            if let Some((part, _)) = c["shape"]["text"].as_str().and_then(Part::of) {
                c["shape"]["text"] = json!(part.kind(who));
            }
        });
    }
    Some(portable(&out).into_owned())
}

/// `settings` without the selections of the photo they were made on: to send them somewhere else,
/// where they are worked out anew.
pub fn portable(settings: &Value) -> Cow<'_, Value> {
    let clear = clear_parts(settings).is_some_and(|c| !c.is_empty());
    if !clear && !components(settings).any(|c| c["shape"]["kind"] == "prompt" && kind_of(&c["shape"]).is_some()) {
        return Cow::Borrowed(settings);
    }
    let mut out = settings.clone();
    // what was tapped or painted to stay clear is that photo's; the subject is found anywhere
    if clear && let Some(parts) = out.get_mut("glow_clear").and_then(Value::as_array_mut) {
        parts.retain(|c| kind_of(&c["shape"]).is_some());
    }
    each_component(&mut out, |c, _| {
        if c["shape"]["kind"] == "prompt" && kind_of(&c["shape"]).is_some() && let Some(shape) = c["shape"].as_object_mut() {
            shape.remove("seg");
            shape.remove("detail");
            if let Some(kind) = shape.get("text").and_then(Value::as_str).and_then(known) {
                shape.insert("text".into(), json!(kind));
            }
        }
    });
    Cow::Owned(out)
}

/// `f` on every mask component, with whether it settles the mask's coordinates as the photo's.
fn each_component(settings: &mut Value, mut f: impl FnMut(&mut Value, &mut bool)) {
    for m in settings.get_mut("masks").and_then(Value::as_array_mut).into_iter().flatten() {
        let mut on_photo = false;
        for c in m.get_mut("components").and_then(Value::as_array_mut).into_iter().flatten() {
            f(c, &mut on_photo);
        }
        if on_photo && let Some(m) = m.as_object_mut() {
            m.insert("on_photo".into(), json!(true));
        }
    }
    for c in settings.get_mut("glow_clear").and_then(Value::as_array_mut).into_iter().flatten() {
        f(c, &mut false);
    }
}

impl Session {
    /// Keep what was selected on photo `id`: `kind` of [`KINDS`], `seg` over the whole photo in its
    /// own coordinates.
    pub fn set_ai_selection(&mut self, id: PhotoId, kind: &str, seg: SegMask) -> bool {
        KINDS.contains(&kind) && self.set_ai_found(id, kind, Selected { seg, detail: Vec::new() })
    }

    /// [`Self::set_ai_selection`] of anything [`wanted`] can ask for, with its close-ups. Nothing found is an answer too.
    pub fn set_ai_found(&mut self, id: PhotoId, kind: &str, found: Selected) -> bool {
        let Some(kind) = known(kind) else { return false };
        let kept = &mut self.ai_selections.0;
        kept.retain(|(p, k, _)| !(*p == id && *k == kind));
        if kept.len() >= KEEP {
            kept.remove(0);
        }
        kept.push((id, kind, found));
        true
    }

    /// Whether [`Self::set_ai_selection`] has had `kind` for photo `id`.
    pub fn has_ai_selection(&self, id: PhotoId, kind: &str) -> bool {
        self.ai_selections.get(id, kind).is_some()
    }

    /// Which of the parts [`wanted`] by `settings` were looked for on photo `id` and aren't on it.
    pub fn ai_missing(&self, id: PhotoId, settings: &Value) -> Vec<&'static str> {
        wanted(settings).into_iter().filter(|k| self.ai_missing_one(id, k)).collect()
    }

    /// Whether `kind`, a part of a person, was looked for on photo `id` and isn't on it.
    pub fn ai_missing_one(&self, id: PhotoId, kind: &str) -> bool {
        Part::of(kind).is_some() && self.ai_selections.get(id, kind).is_some_and(Selected::is_empty)
    }

    /// Whether a preset of nothing but masks ([`only_masks`]) would change nothing on photo `id`: none of what
    /// it selects is there.
    pub fn ai_nothing(&self, id: PhotoId, settings: &Value) -> bool {
        only_masks(settings) && settings["masks"].as_array().is_some_and(|m| m.iter().all(|m| self.nothing_of(id, m)))
    }

    /// Whether `mask` has nothing to stand on: all it is made of was looked for and isn't there.
    fn nothing_of(&self, id: PhotoId, mask: &Value) -> bool {
        let adds = |c: &&Value| c.get("op").and_then(Value::as_str).unwrap_or("add") == "add" && c["hidden"] != json!(true);
        let gone = |c: &Value| c["invert"] != json!(true) && kind_of(&c["shape"]).is_some_and(|(k, _)| self.ai_missing_one(id, k));
        let mut adds = mask["components"].as_array().map(Vec::as_slice).unwrap_or_default().iter().filter(adds).peekable();
        mask["invert"] != json!(true) && adds.peek().is_some() && adds.all(gone)
    }

    /// A preset's `settings` for photo `id`: its masks with that photo's selections in them.
    /// Those not known stay as the preset has them.
    pub fn with_ai_selections<'a>(&self, id: PhotoId, settings: &'a Value) -> Cow<'a, Value> {
        if !wanted(settings).iter().any(|k| self.has_ai_selection(id, k)) {
            return Cow::Borrowed(settings);
        }
        let mut out = settings.clone();
        if let Some(masks) = out.get_mut("masks").and_then(Value::as_array_mut) {
            masks.retain(|m| !self.nothing_of(id, m));
        }
        if clear_parts(settings).is_some_and(<[Value]>::is_empty) && let Some(o) = out.as_object_mut() {
            o.insert("glow_clear".into(), json!([{"shape": {"kind": "subject"}}]));
        }
        each_component(&mut out, |c, on_photo| {
            let Some((kind, others)) = kind_of(&c["shape"]) else { return };
            let Some(found) = self.ai_selections.get(id, kind) else { return };
            let Ok(seg) = serde_json::to_value(&found.seg) else { return };
            let Some(c) = c.as_object_mut() else { return };
            let mut shape = Map::new();
            shape.insert("kind".into(), json!("prompt"));
            shape.insert("text".into(), json!(kind));
            shape.insert("seg".into(), seg);
            if !found.detail.is_empty() {
                shape.insert("detail".into(), json!(found.detail));
            }
            if let Some(edge) = c.get("shape").and_then(|s| s.get("edge")) {
                shape.insert("edge".into(), edge.clone());
            }
            c.insert("shape".into(), Value::Object(shape));
            if others {
                let inverted = c.get("invert").and_then(Value::as_bool).unwrap_or(false);
                c.insert("invert".into(), json!(!inverted));
            }
            if c.get("name").is_none_or(Value::is_null) {
                c.insert("name".into(), match Part::of(kind) {
                    Some((part, _)) => json!(part.title()),
                    None => json!(if others { "Background" } else if kind == "sky" { "Sky" } else { "Subject" }),
                });
            }
            *on_photo = true;
        });
        Cow::Owned(out)
    }

    /// Settings copied from another photo as they go onto photo `id`: their masks of the subject, the sky or a
    /// part of a person with this photo's own selections in them, never with the other's. A mask with one that
    /// isn't there, or that nobody looked for, is left out (the second value says so); with none left, the
    /// photo's own masks stay.
    pub fn copied_for<'a>(&self, id: PhotoId, copied: &'a Value) -> (Cow<'a, Value>, bool) {
        if wanted(copied).is_empty() {
            return (Cow::Borrowed(copied), false);
        }
        let mut out = portable(copied).into_owned();
        let count = |v: &Value| v["masks"].as_array().map_or(0, Vec::len);
        let had = count(&out);
        // (a preset's "the subject" that was never worked out is a rough guess on every photo: that may stay)
        let unknown = |c: &Value| c["shape"]["kind"] == "prompt" && kind_of(&c["shape"]).is_some_and(|(k, _)| !self.has_ai_selection(id, k));
        if let Some(masks) = out.get_mut("masks").and_then(Value::as_array_mut) {
            masks.retain(|m| !m["components"].as_array().is_some_and(|c| c.iter().any(unknown)));
        }
        let mut out = self.with_ai_selections(id, &out).into_owned();
        let left = count(&out);
        if left == 0 && had > 0 && let Some(o) = out.as_object_mut() {
            o.remove("masks");
        }
        (Cow::Owned(out), left < had)
    }

    /// What Glow and Halation leave clear in settings `d` of photo `id`: the photo's own subject as soon as it is
    /// known, and nothing kept that only says so while the slider is at 0. Every edit goes through here.
    pub(crate) fn settle_clear(&self, id: PhotoId, d: &mut DevelopSettings) {
        if d.clear_amount() <= 0.0 {
            if d.glow_clear.as_ref().is_some_and(clear_area::is_plain) {
                d.glow_clear = None;
            }
            return;
        }
        let Some(found) = self.ai_selections.get(id, "subject").filter(|f| f.seg.shows()) else { return };
        match &mut d.glow_clear {
            None => d.glow_clear = clear_area::area(vec![clear_area::subject(Some(found.seg.clone()))]),
            Some(area) => {
                for c in area.components.iter_mut().filter(|c| clear_area::is_subject(c)) {
                    if let MaskShape::Prompt { seg: seg @ None, .. } = &mut c.shape {
                        *seg = Some(found.seg.clone());
                    }
                }
            }
        }
    }

    /// What stays clear of Glow and Halation on photo `id`, or would with the slider up: the edit's own, or the subject
    /// found in this session. `None` while nobody looked.
    pub fn clear_area_of(&self, id: PhotoId) -> Option<Mask> {
        let found = || self.ai_selections.get(id, "subject").map(|f| f.seg.clone());
        let Some(mut own) = self.develop_of(id).and_then(|d| d.glow_clear.clone()) else {
            return clear_area::area(vec![clear_area::subject(Some(found()?))]);
        };
        for c in own.components.iter_mut().filter(|c| clear_area::is_subject(c)) {
            if let MaskShape::Prompt { seg: seg @ None, .. } = &mut c.shape {
                *seg = Some(found()?);
            }
        }
        Some(own)
    }

    /// [`Self::with_ai_selections`] of a whole preset.
    pub fn preset_for<'a>(&self, id: PhotoId, preset: &'a Preset) -> Cow<'a, Preset> {
        match self.with_ai_selections(id, &preset.settings) {
            Cow::Borrowed(_) => Cow::Borrowed(preset),
            Cow::Owned(settings) => Cow::Owned(Preset { settings, ..preset.clone() }),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn seg(v: f32) -> SegMask {
        SegMask::from_logits(4, &[v; 16])
    }

    fn preset() -> Value {
        json!({"light": {"exposure": 0.5}, "masks": [
            {"id": 1, "name": "Behind", "components": [{"shape": {"kind": "background"}}], "adjust": {"saturation": -20.0}},
            {"id": 2, "name": "Them", "components": [{"shape": {"kind": "subject"}}, {"op": "subtract", "shape": {"kind": "sky"}}], "adjust": {"exposure": 0.3}},
        ]})
    }

    #[test]
    fn a_preset_says_what_it_selects() {
        assert_eq!(wanted(&preset()), ["subject", "sky"]);
        assert_eq!(wanted(&json!({"masks": [{"components": [{"shape": {"kind": "prompt", "text": "Sky", "seg": seg(1.0)}}]}]})), ["sky"]);
        assert!(wanted(&json!({"masks": [{"components": [{"shape": {"kind": "prompt", "text": "red car"}}]}]})).is_empty());
        assert!(wanted(&json!({"light": {"exposure": 1.0}})).is_empty());
    }

    #[test]
    fn a_photos_selections_go_into_the_preset() {
        let mut s = Session::with_demo();
        let id = s.active().unwrap();
        let p = Preset { id: "p".into(), name: "P".into(), group: "G".into(), settings: preset(), favorite: false, builtin: false };
        assert!(matches!(s.preset_for(id, &p), Cow::Borrowed(_)), "nothing is known yet: as it is");
        assert!(!s.set_ai_selection(id, "dog", seg(1.0)));
        assert!(s.set_ai_selection(id, "subject", seg(1.0)) && s.set_ai_selection(id, "subject", seg(2.0)));
        s.presets.push(p);
        s.execute("preset.apply", &json!({"id": "p"})).unwrap();
        let d = s.develop_of(id).unwrap();
        assert_eq!(d.light.exposure, 0.5);
        let behind = &d.masks[0].components[0];
        assert!(d.masks[0].on_photo && behind.invert, "the background is all but the subject");
        assert_eq!(behind.name.as_deref(), Some("Background"));
        let MaskShape::Prompt { seg: Some(got), .. } = &behind.shape else { panic!("{behind:?}") };
        assert_eq!(*got, seg(2.0), "the latest one");
        assert!(!d.masks[1].components[0].invert);
        assert_eq!(d.masks[1].components[1].shape, MaskShape::Sky, "the sky wasn't looked for: as the preset has it");
        // a second time adds nothing, and undo takes it all back in one step
        s.execute("preset.apply", &json!({"id": "p"})).unwrap();
        assert_eq!(s.develop_of(id).unwrap().masks.len(), 2);
        s.execute("edit.undo", &json!({})).unwrap();
    }

    #[test]
    fn settings_travel_without_another_photos_selection() {
        let made = json!({"masks": [{"components": [{"name": "Subject", "shape": {"kind": "prompt", "text": "subject", "seg": seg(1.0)}},
            {"shape": {"kind": "prompt", "text": "red car", "seg": seg(1.0)}}]}]});
        let out = portable(&made);
        assert!(out["masks"][0]["components"][0]["shape"].get("seg").is_none());
        assert!(out["masks"][0]["components"][1]["shape"].get("seg").is_some(), "nothing here can find that one again");
        assert_eq!(wanted(&out), ["subject"]);
        assert!(matches!(portable(&preset()), Cow::Borrowed(_)));
    }

    /// `v` in a close-up, nothing around it.
    fn found(v: f32) -> Selected {
        Selected { detail: vec![SegMask { rect: Some([0.2, 0.2, 0.4, 0.4]), ..seg(v) }], ..Selected::none() }
    }

    fn part(text: &str) -> Value {
        json!({"shape": {"kind": "prompt", "text": text}})
    }

    #[test]
    fn parts_of_a_person_are_found_again_on_each_photo() {
        let mut s = Session::with_demo();
        let id = s.active().unwrap();
        // made on the second of three people: elsewhere it is the main one
        let mine = component_of(Part::FaceSkin, Who::One(2), &found(9.0));
        s.execute("mask.addMade", &json!({"masks": [{"name": "Brighten the face", "components": [mine], "adjust": {"exposure": 0.4}}]})).unwrap();
        let made = s.develop_of(id).unwrap().masks[0].clone();
        assert!(made.on_photo && made.adjust.exposure == 0.4, "{made:?}");
        let pid = s.execute("preset.create", &json!({"name": "Brighten the face", "group": "My masks", "masks": [made.id]})).unwrap()["id"].as_str().unwrap().to_string();
        let p = s.presets.iter().find(|p| p.id == pid).cloned().unwrap();
        assert!(only_masks(&p.settings) && finds_itself(&p.settings), "{}", p.settings);
        assert_eq!(wanted(&p.settings), ["face skin, main person"]);
        assert!(p.settings["masks"][0]["components"][0]["shape"].get("detail").is_none(), "no shape of that photo in it");
        // somebody else's face
        s.execute("edit.undo", &json!({})).unwrap();
        assert!(s.set_ai_found(id, "face skin, main person", found(3.0)) && s.ai_missing(id, &p.settings).is_empty());
        s.execute("preset.apply", &json!({"id": pid})).unwrap();
        let d = s.develop_of(id).unwrap();
        let MaskShape::Prompt { detail, text, .. } = &d.masks[0].components[0].shape else { panic!() };
        assert_eq!((detail, text.as_str(), d.masks[0].name.as_str()), (&found(3.0).detail, "face skin, main person", "Brighten the face"));
        // nobody there: nothing changes, and it can be said
        s.execute("edit.undo", &json!({})).unwrap();
        s.set_ai_found(id, "face skin, main person", Selected::none());
        assert_eq!(s.ai_missing(id, &p.settings), ["face skin, main person"]);
        s.execute("preset.apply", &json!({"id": pid})).unwrap();
        assert!(s.develop_of(id).unwrap_or_default().masks.is_empty());
    }

    /// The masks of the photo at `at`, and the shape of the first one's first component.
    fn masks_at(s: &Session, id: PhotoId) -> Vec<lightcraft_develop::Mask> {
        s.develop_of(id).map(|d| d.masks.clone()).unwrap_or_default()
    }

    fn shape_of(m: &lightcraft_develop::Mask, i: usize) -> (&str, Option<&SegMask>, &[SegMask]) {
        let MaskShape::Prompt { text, seg, detail, .. } = &m.components[i].shape else { panic!("{:?}", m.components[i]) };
        (text, seg.as_ref(), detail)
    }

    #[test]
    fn a_pasted_mask_selects_what_is_on_the_photo_it_is_pasted_on() {
        let mut s = Session::with_demo();
        let ids: Vec<PhotoId> = s.visible().iter().copied().take(5).collect();
        s.execute("library.select", &json!({"ids": [ids[0].0]})).unwrap();
        s.execute("mask.add", &json!({"kind": "prompt", "text": "subject", "seg": seg(1.0), "name": "Subject"})).unwrap();
        s.execute("mask.invert", &json!({})).unwrap();
        s.execute("mask.addMade", &json!({"masks": [{"name": "Her face", "components": [component_of(Part::FaceSkin, Who::One(2), &found(9.0))], "adjust": {"exposure": 0.4}}]})).unwrap();
        s.execute("mask.add", &json!({"kind": "radial", "name": "Corner"})).unwrap();
        let copied = masks_at(&s, ids[0]);
        assert_eq!(copied.len(), 3);
        s.execute("develop.copy", &json!({"groups": ["light", "masks"]})).unwrap();
        assert_eq!((wanted(s.clipboard.as_ref().unwrap()), s.clipboard_from), (vec!["subject", "face skin, main person"], Some(ids[0])));
        // the second has a subject and a face of its own, the third a subject and nobody, the fourth wasn't looked at
        s.set_ai_selection(ids[1], "subject", seg(2.0));
        s.set_ai_found(ids[1], "face skin, main person", found(3.0));
        s.set_ai_selection(ids[2], "subject", seg(4.0));
        s.set_ai_found(ids[2], "face skin, main person", Selected::none());
        let out = s.execute("develop.paste", &json!({"ids": ids.iter().take(4).map(|i| i.0).collect::<Vec<_>>(), "anew": true})).unwrap();
        assert_eq!(out["without"], json!([ids[2].0, ids[3].0]), "{out}");
        assert_eq!(masks_at(&s, ids[0]), copied, "the photo it was copied from keeps its own");
        assert_eq!(out["changed"], json!(4), "it was pasted on each of them: {out}");
        let second = masks_at(&s, ids[1]);
        assert_eq!(second.len(), 3);
        assert_eq!(shape_of(&second[0], 0), ("subject", Some(&seg(2.0)), &[][..]));
        assert_eq!((second[0].invert, second[0].components[0].invert), (copied[0].invert, copied[0].components[0].invert), "still the background");
        assert_eq!((shape_of(&second[1], 0).0, shape_of(&second[1], 0).2, second[1].adjust.exposure), ("face skin, main person", &found(3.0).detail[..], 0.4));
        assert_eq!(second[2].components, copied[2].components, "drawn by hand: in its place");
        let third = masks_at(&s, ids[2]);
        assert_eq!(third.iter().map(|m| m.name.as_str()).collect::<Vec<_>>(), ["Subject", "Corner"]);
        assert_eq!(shape_of(&third[0], 0).1, Some(&seg(4.0)));
        assert_eq!(masks_at(&s, ids[3]).iter().map(|m| m.name.as_str()).collect::<Vec<_>>(), ["Corner"], "never the other photo's shape");
        // one step back takes all of it
        s.execute("edit.undo", &json!({})).unwrap();
        assert!(ids[1..4].iter().all(|id| masks_at(&s, *id).is_empty()));
        assert!(s.execute("develop.paste", &json!({"anew": 1})).is_err());
    }

    #[test]
    fn a_photo_keeps_its_own_masks_where_nothing_copied_is_on_it() {
        let mut s = Session::with_demo();
        let ids: Vec<PhotoId> = s.visible().iter().copied().take(2).collect();
        s.execute("library.select", &json!({"ids": [ids[1].0]})).unwrap();
        s.execute("mask.add", &json!({"kind": "radial", "name": "Mine"})).unwrap();
        s.execute("library.select", &json!({"ids": [ids[0].0]})).unwrap();
        s.execute("develop.set", &json!({"control": "light.exposure", "value": 0.5})).unwrap();
        s.execute("mask.addMade", &json!({"masks": [{"name": "Hair", "components": [component_of(Part::Hair, Who::Everyone, &found(9.0))]}]})).unwrap();
        s.set_ai_found(ids[1], "hair", Selected::none());
        // as from the photo edited before
        s.execute("library.select", &json!({"ids": [ids[1].0]})).unwrap();
        s.execute("develop.copy", &json!({"groups": ["light", "masks"]})).unwrap();
        let out = s.execute("develop.pastePrevious", &json!({"anew": true})).unwrap();
        assert_eq!((&out["changed"], &out["without"]), (&json!(1), &json!([ids[1].0])), "{out}");
        let d = s.develop_of(ids[1]).unwrap();
        assert_eq!((d.light.exposure, d.masks[0].name.as_str(), d.masks.len()), (0.5, "Mine", 1));
        // (the masks alone, none of them there: nothing was done to it)
        let out = s.execute("develop.pastePrevious", &json!({"anew": true, "groups": ["masks"]})).unwrap();
        assert_eq!((&out["changed"], &out["without"]), (&json!(0), &json!([ids[1].0])), "{out}");
        s.set_ai_found(ids[1], "hair", found(2.0));
        s.execute("develop.pastePrevious", &json!({"anew": true})).unwrap();
        assert_eq!(shape_of(&masks_at(&s, ids[1])[0], 0), ("hair", Some(&Selected::none().seg), &found(2.0).detail[..]));
    }

    fn component_of(p: Part, who: Who, f: &Selected) -> Value {
        crate::parts::component(p, who, f)
    }

    #[test]
    fn a_mask_with_something_left_stays() {
        let mut s = Session::with_demo();
        let id = s.active().unwrap();
        s.set_ai_found(id, "teeth", Selected::none());
        s.set_ai_found(id, "iris", found(5.0));
        let settings = json!({"light": {"exposure": 0.1}, "masks": [
            {"name": "Teeth", "components": [part("teeth")]},
            {"name": "Teeth and eyes", "components": [part("teeth"), part("iris")]},
            {"name": "All but the teeth", "components": [{"invert": true, "shape": part("teeth")["shape"]}]},
            {"name": "Eyes without teeth", "components": [part("iris"), {"op": "subtract", "shape": part("teeth")["shape"]}]},
            {"name": "Hair", "components": [part("hair")]},
        ]});
        let out = s.with_ai_selections(id, &settings);
        let names: Vec<&str> = out["masks"].as_array().unwrap().iter().map(|m| m["name"].as_str().unwrap()).collect();
        assert_eq!(names, ["Teeth and eyes", "All but the teeth", "Eyes without teeth", "Hair"], "the hair wasn't looked for");
        assert_eq!(out["masks"][0]["components"][1]["name"], "Iris");
        assert_eq!(wanted(&settings), ["iris", "teeth", "hair"]);
    }

    #[test]
    fn what_was_drawn_by_hand_stays_in_its_place() {
        let of = |shape: Value| json!({"masks": [{"components": [{"shape": shape}]}]});
        assert!(finds_itself(&of(json!({"kind": "prompt", "text": "lips"}))) && finds_itself(&of(json!({"kind": "sky"}))) && finds_itself(&of(json!({"kind": "luminanceRange"}))));
        assert!(!finds_itself(&of(json!({"kind": "radial"}))) && !finds_itself(&of(json!({"kind": "prompt", "text": "object"}))));
        assert!(!only_masks(&json!({"masks": []})) && !only_masks(&preset()));
        let all = json!({"masks": [{"id": 1, "components": [part("hair, person 2")]}, {"id": 2, "components": [part("lips")]}]});
        assert_eq!(masks_to_save(&all, &[1], Some(Who::Everyone)).unwrap()["masks"][0]["components"][0]["shape"]["text"], "hair");
        assert!(masks_to_save(&all, &[7], None).is_none());
    }

    #[test]
    fn only_so_many_are_kept() {
        let mut s = Session::with_demo();
        for n in 0..KEEP as u64 + 3 {
            s.set_ai_selection(PhotoId(n), "sky", seg(1.0));
        }
        assert!(!s.has_ai_selection(PhotoId(2), "sky") && s.has_ai_selection(PhotoId(3), "sky"));
    }
}
