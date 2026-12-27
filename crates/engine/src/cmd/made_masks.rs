//! Masks made outside the engine (parts of a person, [`crate::parts`]): added whole, in one step; and
//! masks saved under a name, as a preset of nothing but masks.

use lightcraft_develop::{DevelopSettings, Mask, MaskComponent, MaskOp};
use serde_json::{Value, json};

use super::masks::{clamp_local, masks_edit};
use super::{CommandSpec, bad, cmd, has_active, str_param};
use crate::Result;
use crate::ai_selections::masks_to_save;
use crate::parts::Who;

/// The most masks added at once.
const MOST: usize = 32;

fn parsed(p: &Value, c: &str) -> Result<Vec<(Mask, bool)>> {
    let given = p.get("masks").and_then(Value::as_array).filter(|m| (1..=MOST).contains(&m.len())).ok_or_else(|| bad(c, "missing masks"))?;
    let one = |m: &Value| {
        let mask: Mask = serde_json::from_value(m.clone()).map_err(|e| bad(c, e.to_string()))?;
        if mask.components.is_empty() { Err(bad(c, "a mask of nothing")) } else { Ok((mask, m.get("adjust").is_some())) }
    };
    given.iter().map(one).collect()
}

/// The settings of a preset with the masks `p` names, of a photo with `d`.
pub(super) fn to_save(d: &DevelopSettings, p: &Value, c: &str) -> Result<Value> {
    let ids: Vec<u32> = p.get("masks").and_then(Value::as_array).into_iter().flatten().filter_map(|v| v.as_u64().and_then(|n| u32::try_from(n).ok())).collect();
    let who = match str_param(p, "people") {
        Some("everyone") => Some(Who::Everyone),
        Some("main") => Some(Who::Main),
        Some(other) => return Err(bad(c, format!("unknown people `{other}`"))),
        None => None,
    };
    masks_to_save(&json!({"masks": d.masks}), &ids, who).ok_or_else(|| bad(c, "no such mask"))
}

pub fn specs() -> Vec<CommandSpec> {
    vec![cmd!(
        "mask.addMade",
        "Add Masks",
        [],
        None,
        "{masks: [mask as in the settings: name, components, adjust?], id?: maskId (their components go into this mask instead), op?: add|subtract|intersect} -> {activeMask, added: [maskId]}: in one step",
        has_active,
        |s, p| {
            let c = "mask.addMade";
            let given = parsed(p, c)?;
            let into = match p.get("id") {
                None | Some(Value::Null) => None,
                Some(v) => Some(v.as_u64().and_then(|n| u32::try_from(n).ok()).ok_or_else(|| bad(c, "bad mask id"))?),
            };
            let op: MaskOp = serde_json::from_value(p.get("op").cloned().unwrap_or(json!("add"))).map_err(|e| bad(c, e.to_string()))?;
            let adjust = super::mask_effects::new_mask_adjust(s, "subject");
            let mut next = s.active().and_then(|id| s.develop_of(id)).map(|d| d.next_mask_id()).unwrap_or(1);
            let mut added: Vec<u32> = Vec::new();
            let mut out = masks_edit(s, c, if into.is_some() { "Edit Mask" } else { "Add Mask" }, |masks, active| {
                if let Some(into) = into {
                    let at = masks.iter_mut().find(|m| m.id == into).ok_or_else(|| bad(c, format!("no mask {into}")))?;
                    at.components.extend(given.into_iter().flat_map(|(m, _)| m.components).map(|k| MaskComponent { op, ..k }));
                    *active = Some(into);
                    return Ok(());
                }
                for (m, own) in given {
                    while masks.iter().any(|q| q.id == next) {
                        next = next.checked_add(1).unwrap_or(1);
                    }
                    let name = if m.name.trim().is_empty() { format!("Mask {next}") } else { m.name };
                    let adjust = if own { clamp_local(m.adjust) } else { adjust.clone() };
                    masks.push(Mask { id: next, name, adjust, on_photo: true, ..m });
                    added.push(next);
                }
                *active = added.last().copied();
                Ok(())
            })?;
            out["added"] = json!(added);
            Ok(out)
        }
    )]
}

#[cfg(test)]
mod tests {
    use crate::Session;
    use serde_json::json;

    #[test]
    fn several_masks_come_in_one_step_and_parts_go_into_a_mask() {
        let mut s = Session::with_demo();
        let id = s.active().unwrap();
        let of = |t: &str| json!({"name": t, "components": [{"shape": {"kind": "prompt", "text": t}}]});
        let out = s.execute("mask.addMade", &json!({"masks": [of("hair"), of("lips")]})).unwrap();
        assert_eq!((out["added"].clone(), out["activeMask"].clone()), (json!([1, 2]), json!(2)));
        s.execute("mask.addMade", &json!({"masks": [of("teeth")], "id": 1, "op": "subtract"})).unwrap();
        let d = s.develop_of(id).unwrap();
        assert_eq!((d.masks.len(), d.masks[0].components.len()), (2, 2));
        assert_eq!(serde_json::to_value(d.masks[0].components[1].op).unwrap(), "subtract");
        s.execute("edit.undo", &json!({})).unwrap();
        s.execute("edit.undo", &json!({})).unwrap();
        assert!(s.develop_of(id).unwrap_or_default().masks.is_empty(), "both masks were one step");
        for wrong in [json!({}), json!({"masks": []}), json!({"masks": [{"name": "x"}]}), json!({"masks": [of("hair")], "id": 9}), json!({"masks": [of("hair")], "op": "x"})] {
            assert!(s.execute("mask.addMade", &wrong).is_err(), "{wrong}");
        }
        assert!(s.execute("preset.create", &json!({"name": "x", "masks": [4]})).is_err());
    }

    #[test]
    fn a_preset_holds_what_is_looked_for_and_not_what_was_found() {
        let mut s = Session::with_demo();
        let seg = serde_json::to_value(lightcraft_develop::SegMask::from_logits(2, &[4.0; 4])).unwrap();
        let mask = json!({"name": "Hair", "components": [{"shape": {"kind": "prompt", "text": "hair", "seg": seg}}]});
        s.execute("mask.addMade", &json!({"masks": [mask]})).unwrap();
        let shape = |s: &Session| s.presets.iter().find(|p| p.name == "P").unwrap().settings["masks"][0]["components"][0]["shape"].clone();
        s.execute("preset.create", &json!({"name": "P", "groups": ["masks"]})).unwrap();
        assert_eq!(shape(&s), json!({"kind": "prompt", "text": "hair"}));
        let id = s.presets.iter().find(|p| p.name == "P").unwrap().id.clone();
        for groups in [json!({"id": id}), json!({"id": id, "groups": ["masks"]})] {
            s.execute("preset.update", &groups).unwrap();
            assert_eq!(shape(&s), json!({"kind": "prompt", "text": "hair"}));
        }
    }
}
