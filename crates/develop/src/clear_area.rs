//! What Glow and Halation leave clear ([`crate::Effects::clear`]): the photo's subject, what was tapped or painted
//! besides it, and what was left out of it.
//!
//! It is one mask of its own ([`DevelopSettings::glow_clear`]), not among the photo's masks: it changes no pixel by
//! itself. The JSON has its parts only (`glow_clear: [component, …]`), left out while there are none; apps that don't know it
//! read the rest.

use serde::{Deserialize, Deserializer, Serialize, Serializer};

use crate::{DevelopSettings, Mask, MaskComponent, MaskOp, MaskShape, SegMask};

/// The id the area has where a mask is asked for by its id: past any of the photo's own.
pub const CLEAR_MASK: u32 = u16::MAX as u32;
/// The text of the subject's selection ([`MaskShape::Prompt`]).
pub const SUBJECT: &str = "subject";

/// The area made of `components`; `None` without any.
pub fn area(components: Vec<MaskComponent>) -> Option<Mask> {
    (!components.is_empty()).then(|| Mask { id: CLEAR_MASK, name: "Keep subject clear".into(), components, ..Mask::default() })
}

/// The found subject as a part of the area.
pub fn subject(seg: Option<SegMask>) -> MaskComponent {
    let shape = MaskShape::Prompt { text: SUBJECT.into(), seg, detail: Vec::new(), edge: 0.0 };
    MaskComponent { name: None, op: MaskOp::Add, invert: false, hidden: false, shape }
}

/// Whether `c` is the found subject.
pub fn is_subject(c: &MaskComponent) -> bool {
    matches!(&c.shape, MaskShape::Prompt { text, .. } if text.trim().eq_ignore_ascii_case(SUBJECT))
}

/// Whether nobody changed the area: it is the found subject and nothing else.
pub fn is_plain(area: &Mask) -> bool {
    matches!(&area.components[..], [c] if is_subject(c) && !c.hidden && !c.invert && c.op == MaskOp::Add)
}

/// The area as it counts: without its hidden parts and what is left out before anything was added. `None` when
/// nothing stays clear.
pub fn standing(area: &Mask) -> Option<Mask> {
    let mut m = area.clone();
    m.components.retain(|c| !c.hidden);
    let first = m.components.iter().position(|c| c.op == MaskOp::Add)?;
    m.components.drain(..first);
    Some(m)
}

impl DevelopSettings {
    /// How much of Glow and Halation is kept off the area, 0..1.
    pub fn clear_amount(&self) -> f32 {
        let v = self.effects.clear;
        if v.is_finite() { (v.clamp(0.0, 100.0) / 100.0) as f32 } else { 0.0 }
    }
}

pub(crate) fn serialize<S: Serializer>(area: &Option<Mask>, s: S) -> Result<S::Ok, S::Error> {
    area.as_ref().map(|m| &m.components[..]).unwrap_or_default().serialize(s)
}

pub(crate) fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<Option<Mask>, D::Error> {
    Ok(area(Option::<Vec<MaskComponent>>::deserialize(d)?.unwrap_or_default()))
}
