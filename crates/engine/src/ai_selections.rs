//! AI selections worked out outside the engine (a phone's own small models), kept for each photo
//! while the session runs, and used by the presets that ask for them.
//!
//! A preset says *what* to select ("the subject", "the background", "the sky"), not where it is:
//! that differs from photo to photo. Where nothing found it, the pipeline falls back to a rough guess
//! ([`lightcraft_develop::MaskShape::Subject`]). An app that has a model of its own asks
//! [`wanted`] what a preset needs, works it out from [`Session::segment_input_job`], hands it over
//! with [`Session::set_ai_selection`], and every use of a preset on that photo — applying it, its
//! previews, an export with its look — has the real selection in it.

use std::borrow::Cow;

use lightcraft_catalog::PhotoId;
use lightcraft_develop::{Preset, SegMask};
use serde_json::{Map, Value, json};

use crate::Session;

/// What can be selected. A background is everything but the subject.
pub const KINDS: [&str; 2] = ["subject", "sky"];

/// How many photos' selections are kept (a selection is tens of kilobytes).
const KEEP: usize = 24;

/// Selections by photo, the latest last.
#[derive(Default)]
pub struct Selections(Vec<(PhotoId, &'static str, SegMask)>);

impl Selections {
    fn get(&self, id: PhotoId, kind: &str) -> Option<&SegMask> {
        self.0.iter().find(|(p, k, _)| *p == id && *k == kind).map(|(.., s)| s)
    }
}

/// The selection a mask component's shape stands for, and whether it means everything else.
/// (A selection made by hand and saved in a preset is another photo's: it is wanted anew.)
fn kind_of(shape: &Value) -> Option<(&'static str, bool)> {
    match shape.get("kind")?.as_str()? {
        "subject" => Some(("subject", false)),
        "background" => Some(("subject", true)),
        "sky" => Some(("sky", false)),
        "prompt" => {
            let text = shape.get("text")?.as_str()?.trim();
            KINDS.into_iter().find(|k| text.eq_ignore_ascii_case(k)).map(|k| (k, false))
        }
        _ => None,
    }
}

fn components(settings: &Value) -> impl Iterator<Item = &Value> {
    let masks = settings.get("masks").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default();
    masks.iter().flat_map(|m| m.get("components").and_then(Value::as_array).map(Vec::as_slice).unwrap_or_default())
}

/// What the masks in a preset's `settings` select by themselves, of [`KINDS`].
pub fn wanted(settings: &Value) -> Vec<&'static str> {
    KINDS.into_iter().filter(|k| components(settings).any(|c| c.get("shape").and_then(kind_of).is_some_and(|(have, _)| have == *k))).collect()
}

/// `settings` without the selections of the photo they were made on: to send them somewhere else,
/// where they are worked out anew.
pub fn portable(settings: &Value) -> Cow<'_, Value> {
    if !components(settings).any(|c| c["shape"]["kind"] == "prompt" && kind_of(&c["shape"]).is_some()) {
        return Cow::Borrowed(settings);
    }
    let mut out = settings.clone();
    each_component(&mut out, |c, _| {
        if c["shape"]["kind"] == "prompt" && kind_of(&c["shape"]).is_some() && let Some(shape) = c["shape"].as_object_mut() {
            shape.remove("seg");
            shape.remove("detail");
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
}

impl Session {
    /// Keep what was selected on photo `id`: `kind` of [`KINDS`], `seg` over the whole photo in its
    /// own coordinates.
    pub fn set_ai_selection(&mut self, id: PhotoId, kind: &str, seg: SegMask) -> bool {
        let Some(kind) = KINDS.into_iter().find(|k| *k == kind) else { return false };
        let kept = &mut self.ai_selections.0;
        kept.retain(|(p, k, _)| !(*p == id && *k == kind));
        if kept.len() >= KEEP {
            kept.remove(0);
        }
        kept.push((id, kind, seg));
        true
    }

    /// Whether [`Self::set_ai_selection`] has had `kind` for photo `id`.
    pub fn has_ai_selection(&self, id: PhotoId, kind: &str) -> bool {
        self.ai_selections.get(id, kind).is_some()
    }

    /// A preset's `settings` for photo `id`: its masks with that photo's selections in them.
    /// Those not known stay as the preset has them.
    pub fn with_ai_selections<'a>(&self, id: PhotoId, settings: &'a Value) -> Cow<'a, Value> {
        if !wanted(settings).iter().any(|k| self.has_ai_selection(id, k)) {
            return Cow::Borrowed(settings);
        }
        let mut out = settings.clone();
        each_component(&mut out, |c, on_photo| {
            let Some((kind, others)) = kind_of(&c["shape"]) else { return };
            let Some(seg) = self.ai_selections.get(id, kind).and_then(|s| serde_json::to_value(s).ok()) else { return };
            let Some(c) = c.as_object_mut() else { return };
            let mut shape = Map::new();
            shape.insert("kind".into(), json!("prompt"));
            shape.insert("text".into(), json!(kind));
            shape.insert("seg".into(), seg);
            if let Some(edge) = c.get("shape").and_then(|s| s.get("edge")) {
                shape.insert("edge".into(), edge.clone());
            }
            c.insert("shape".into(), Value::Object(shape));
            if others {
                let inverted = c.get("invert").and_then(Value::as_bool).unwrap_or(false);
                c.insert("invert".into(), json!(!inverted));
            }
            if c.get("name").is_none_or(Value::is_null) {
                c.insert("name".into(), json!(if others { "Background" } else if kind == "sky" { "Sky" } else { "Subject" }));
            }
            *on_photo = true;
        });
        Cow::Owned(out)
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
    use lightcraft_develop::MaskShape;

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

    #[test]
    fn only_so_many_are_kept() {
        let mut s = Session::with_demo();
        for n in 0..KEEP as u64 + 3 {
            s.set_ai_selection(PhotoId(n), "sky", seg(1.0));
        }
        assert!(!s.has_ai_selection(PhotoId(2), "sky") && s.has_ai_selection(PhotoId(3), "sky"));
    }
}
