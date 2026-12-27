//! Masks for parts of a person: the eyes, the hair, the clothes… Four small models outside the
//! engine look at a photo ([`Finder`] says which, at what, and takes their answers), after another
//! one has outlined who is on it ([`crate::removal::people::View`]). What comes out is kept as any
//! AI selection: a `Prompt` whose text is the part's name ([`Part::kind`]), with its grids.
//!
//! The rules are here, so that a phone and a computer that only run the models find the same.

mod body;
mod face;
mod finder;
mod grid;
#[cfg(test)]
mod tests;

use lightcraft_develop::SegMask;
use serde_json::{Value, json};

pub use finder::{Finder, Model, Person, Step};

/// Long edge of the picture parts are looked for on.
pub const EDGE: usize = 2048;

/// Something of a person that can be selected.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub enum Part {
    FaceSkin,
    UnderEyes,
    Eyebrows,
    Iris,
    EyeWhites,
    Lips,
    Teeth,
    Beard,
    Hair,
    Neck,
    Arms,
    Hands,
    Legs,
    Top,
    Trousers,
    Shoes,
    /// All of the neck, the arms, the hands and the legs that is bare.
    BodySkin,
    /// Top, trousers and shoes.
    Clothes,
    Person,
}

/// Whose part a saved selection looks for on another photo.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Who {
    Everyone,
    /// The largest person.
    Main,
    /// One of several (counted from 1, from the left): on another photo, that is the main one.
    One(usize),
}

/// Each part with the text its selection has for everyone and for the main person.
const PARTS: [(Part, &str, &str); 19] = [
    (Part::FaceSkin, "face skin", "face skin, main person"),
    (Part::UnderEyes, "under the eyes", "under the eyes, main person"),
    (Part::Eyebrows, "eyebrows", "eyebrows, main person"),
    (Part::Iris, "iris", "iris, main person"),
    (Part::EyeWhites, "eye whites", "eye whites, main person"),
    (Part::Lips, "lips", "lips, main person"),
    (Part::Teeth, "teeth", "teeth, main person"),
    (Part::Beard, "beard", "beard, main person"),
    (Part::Hair, "hair", "hair, main person"),
    (Part::Neck, "neck", "neck, main person"),
    (Part::Arms, "arms", "arms, main person"),
    (Part::Hands, "hands", "hands, main person"),
    (Part::Legs, "legs", "legs, main person"),
    (Part::Top, "top", "top, main person"),
    (Part::Trousers, "trousers", "trousers, main person"),
    (Part::Shoes, "shoes", "shoes, main person"),
    (Part::BodySkin, "body skin", "body skin, main person"),
    (Part::Clothes, "clothes", "clothes, main person"),
    (Part::Person, "whole person", "whole person, main person"),
];

/// Each part by itself.
const PARTS_ALONE: [[Part; 1]; 19] = {
    let mut out = [[Part::FaceSkin]; 19];
    let mut i = 0;
    while i < out.len() {
        out[i] = [PARTS[i].0];
        i += 1;
    }
    out
};

impl Part {
    pub fn all() -> impl Iterator<Item = Part> {
        PARTS.iter().map(|p| p.0)
    }

    /// The parts it is put together from: itself, or several.
    pub fn made_of(self) -> &'static [Part] {
        match self {
            Part::BodySkin => &[Part::Neck, Part::Arms, Part::Hands, Part::Legs],
            Part::Clothes => &[Part::Top, Part::Trousers, Part::Shoes],
            _ => &PARTS_ALONE[self as usize],
        }
    }

    /// Its place in [`PARTS`].
    fn index(self) -> usize {
        self as usize
    }

    /// Its name in a selection for everyone ("face skin"): what it is called wherever it is kept.
    pub fn name(self) -> &'static str {
        PARTS[self.index()].1
    }

    /// The text of its selection for `who`, where that can be found again on any photo.
    pub fn kind(self, who: Who) -> &'static str {
        let (_, all, main) = PARTS[self.index()];
        if who == Who::Everyone { all } else { main }
    }

    /// What a mask of it is called ("Face skin").
    pub fn title(self) -> String {
        let mut c = self.name().chars();
        c.next().map(|f| f.to_uppercase().chain(c).collect()).unwrap_or_default()
    }

    /// The part and whose a selection's text names.
    pub fn of(text: &str) -> Option<(Part, Who)> {
        let text = text.trim().to_ascii_lowercase();
        let (name, who) = match text.rsplit_once(", ") {
            None => (text.as_str(), Who::Everyone),
            Some((n, "main person")) => (n, Who::Main),
            Some((n, one)) => (n, Who::One(one.strip_prefix("person ")?.parse().ok().filter(|i| *i > 0)?)),
        };
        PARTS.iter().find(|p| p.1 == name).map(|p| (p.0, who))
    }
}

/// The text of a selection of `part` for `who`.
pub fn text(part: Part, who: Who) -> String {
    match who {
        Who::One(i) => format!("{}, person {i}", part.name()),
        who => part.kind(who).to_string(),
    }
}

/// `found` as a component of a mask, in the form settings have it.
pub fn component(part: Part, who: Who, found: &Selected) -> Value {
    json!({"name": part.title(), "shape": {"kind": "prompt", "text": text(part, who), "seg": found.seg, "detail": found.detail}})
}

/// What was found for a selection: nothing outside of `detail`, the close-ups that hold it.
#[derive(Clone, Debug, PartialEq)]
pub struct Selected {
    pub seg: SegMask,
    pub detail: Vec<SegMask>,
}

impl Selected {
    /// Nothing.
    pub fn none() -> Selected {
        Selected { seg: SegMask::from_logits(2, &[-15.0; 4]), detail: Vec::new() }
    }

    pub fn is_empty(&self) -> bool {
        self.detail.is_empty()
    }
}
