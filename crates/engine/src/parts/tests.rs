//! A drawn person, looked at by stand-ins for the models that go by its colours.

use super::face::{self, BROWS, CHEEKS, CHIN, EYES, IRIS, LIPS, MOUTH, NOSE};
use super::*;
use crate::removal::people::{Outline, View};

const WIDE: usize = 480;
const HIGH: usize = 800;
const GREEN: [f64; 3] = [70.0, 130.0, 70.0];
const HAIR: [f64; 3] = [40.0, 28.0, 24.0];
const BODY: [f64; 3] = [190.0, 120.0, 90.0];
const FACE: [f64; 3] = [235.0, 190.0, 165.0];
const TOP: [f64; 3] = [40.0, 60.0, 190.0];
const TROUSERS: [f64; 3] = [90.0, 90.0, 120.0];
const SHOES: [f64; 3] = [225.0, 225.0, 40.0];
const LIP: [f64; 3] = [200.0, 60.0, 80.0];
const EYE: [f64; 3] = [250.0, 250.0, 250.0];

/// What the lower face is like.
#[derive(Clone, Copy, PartialEq)]
enum Lower {
    Smooth,
    Shadow,
    Beard,
}

/// Somebody at `x`, `y` with a size of their own.
#[derive(Clone, Copy)]
struct Body {
    x: f64,
    y: f64,
    size: f64,
    lower: Lower,
}

const HEAD: ([f64; 2], [f64; 2]) = ([240.0, 110.0], [45.0, 58.0]);

fn round(p: [f64; 2], c: [f64; 2], r: [f64; 2]) -> bool {
    ((p[0] - c[0]) / r[0]).powi(2) + ((p[1] - c[1]) / r[1]).powi(2) <= 1.0
}

fn bar(p: [f64; 2], a: [f64; 2], b: [f64; 2], r: f64) -> bool {
    let d = [b[0] - a[0], b[1] - a[1]];
    let t = (((p[0] - a[0]) * d[0] + (p[1] - a[1]) * d[1]) / (d[0] * d[0] + d[1] * d[1])).clamp(0.0, 1.0);
    (p[0] - a[0] - d[0] * t).hypot(p[1] - a[1] - d[1] * t) <= r
}

fn within(p: [f64; 2], r: [f64; 4]) -> bool {
    p[0] >= r[0] && p[1] >= r[1] && p[0] < r[2] && p[1] < r[3]
}

/// The colour of the person at `p`, where they are.
fn colour(p: [f64; 2], lower: Lower) -> Option<[f64; 3]> {
    let side = if p[0] < 240.0 { 0 } else { 1 };
    let m = [if side == 0 { p[0] } else { 480.0 - p[0] }, p[1]];
    if round(p, HEAD.0, HEAD.1) {
        if round(p, [240.0, 145.0], [13.0, 4.0]) {
            return Some(EYE);
        }
        if round(p, [240.0, 145.0], [18.0, 8.0]) {
            return Some(LIP);
        }
        if round(m, [222.0, 105.0], [4.0, 4.0]) {
            return Some([70.0, 50.0, 40.0]);
        }
        if round(m, [222.0, 105.0], [11.0, 6.0]) {
            return Some(EYE);
        }
        if within(m, [210.0, 87.0, 234.0, 92.0]) {
            return Some([80.0, 60.0, 50.0]);
        }
        if p[1] < 78.0 {
            return Some(HAIR);
        }
        let grain = f64::from(((p[0] * 1.7) as i64 * 31 + (p[1] * 1.7) as i64 * 17) % 5 == 0);
        return Some(match lower {
            _ if p[1] < 138.0 => FACE,
            Lower::Smooth => FACE,
            Lower::Shadow => FACE.map(|v| v * (1.0 - 0.5 * ((p[1] - 138.0) / 9.0).min(1.0))),
            Lower::Beard => FACE.map(|v| v * (0.3 + 0.45 * grain)),
        });
    }
    if bar(m, [142.0, 410.0], [137.0, 452.0], 14.0) || bar(m, [186.0, 205.0], [152.0, 310.0], 14.0) || bar(m, [152.0, 310.0], [142.0, 410.0], 12.0) {
        return Some(BODY);
    }
    if within(p, [222.0, 160.0, 258.0, 190.0]) {
        return Some(BODY);
    }
    if within(p, [184.0, 188.0, 296.0, 430.0]) {
        return Some(TOP);
    }
    if within(m, [186.0, 430.0, 237.0, 716.0]) {
        return Some(TROUSERS);
    }
    within(m, [176.0, 716.0, 237.0, 748.0]).then_some(SHOES)
}

/// COCO's joints, the left one and the right one.
const JOINTS: [[f64; 2]; 17] = [
    [240.0, 118.0], [258.0, 104.0], [222.0, 104.0], [282.0, 108.0], [198.0, 108.0], [290.0, 202.0], [190.0, 202.0], [328.0, 310.0], [152.0, 310.0], [338.0, 410.0], [142.0, 410.0],
    [266.0, 430.0], [214.0, 430.0], [266.0, 575.0], [214.0, 575.0], [266.0, 714.0], [214.0, 714.0],
];
/// All of them, with a little around it.
const RECT: [f64; 4] = [118.0, 48.0, 362.0, 752.0];

struct Scene {
    people: Vec<Body>,
    /// Whether the models see a face.
    faces: bool,
}

impl Scene {
    fn one(lower: Lower) -> Scene {
        Scene { people: vec![Body { x: 0.0, y: 0.0, size: 1.0, lower }], faces: true }
    }

    fn rgba(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(WIDE * HIGH * 4);
        for i in 0..WIDE * HIGH {
            let (x, y) = ((i % WIDE) as f64 + 0.5, (i / WIDE) as f64 + 0.5);
            let c = self.people.iter().find_map(|b| colour([(x - b.x) / b.size, (y - b.y) / b.size], b.lower)).unwrap_or(GREEN);
            out.extend(c.map(|v| v as u8));
            out.push(255);
        }
        out
    }

    fn view(&self) -> View {
        let outline = |b: &Body| {
            let r = [b.x + RECT[0] * b.size, b.y + RECT[1] * b.size, b.x + RECT[2] * b.size, b.y + RECT[3] * b.size];
            let (w, h) = (96, 256);
            let at = |i: usize| [RECT[0] + ((i % w) as f64 + 0.5) / w as f64 * (RECT[2] - RECT[0]), RECT[1] + ((i / w) as f64 + 0.5) / h as f64 * (RECT[3] - RECT[1])];
            let data = (0..w * h).map(|i| if colour(at(i), Lower::Smooth).is_some() { 255 } else { 0 }).collect();
            Outline { label: 0, score: 0.9, rect: [r[0] / WIDE as f64, r[1] / HIGH as f64, r[2] / WIDE as f64, r[3] / HIGH as f64], width: w, height: h, data }
        };
        View { rect: [0.0, 0.0, 1.0, 1.0], outlines: self.people.iter().map(outline).collect() }
    }

    fn finder(&self) -> Finder {
        Finder::new(WIDE, HIGH, self.rgba(), &[self.view()]).unwrap()
    }

    /// The models' answers to `s`.
    fn answer(&self, s: &Step) -> Vec<Vec<f32>> {
        match s.model {
            Model::Pose => {
                assert_eq!(s.shape, [1, 3, 256, 192]);
                let q = super::body::Joints::square(RECT);
                let (mut across, mut down) = (vec![0.0; 17 * 384], vec![0.0; 17 * 512]);
                for (j, p) in JOINTS.iter().enumerate() {
                    across[j * 384 + ((p[0] - q[0]) / (q[2] - q[0]) * 384.0) as usize] = 0.9;
                    down[j * 512 + ((p[1] - q[1]) / (q[3] - q[1]) * 512.0) as usize] = 0.9;
                }
                vec![across, down]
            }
            Model::Face => {
                let (mut boxes, mut scores) = (vec![0.0; face::ANCHORS * 16], vec![-20.0; face::ANCHORS]);
                if let Some(b) = head(&s.input, 128, |v| (v + 1.0) * 127.5).filter(|_| self.faces) {
                    let (cx, cy, w) = ((b[0] + b[2]) / 2.0, (b[1] + b[3]) / 2.0, b[2] - b[0]);
                    // (what each answers counts from the middle of its place: the first one's is at 4, 4)
                    boxes[..8].copy_from_slice(&[cx - 4.0, cy - 4.0, w, w, cx - w * 0.2 - 4.0, cy - 4.0, cx + w * 0.2 - 4.0, cy - 4.0].map(|v| v as f32));
                    scores[0] = 6.0;
                }
                vec![boxes, scores]
            }
            Model::Points => {
                let b = head(&s.input, 256, |v| v * 255.0).unwrap();
                let (c, r) = HEAD;
                let to = |p: [f64; 2]| [b[0] + (p[0] - c[0] + r[0]) / (2.0 * r[0]) * (b[2] - b[0]), b[1] + (p[1] - c[1] + r[1]) / (2.0 * r[1]) * (b[3] - b[1])];
                let on = |c: [f64; 2], r: [f64; 2], from: f64, k: f64| {
                    let (s, q) = ((from + k) * std::f64::consts::TAU).sin_cos();
                    [c[0] + r[0] * q, c[1] + r[1] * s]
                };
                let mut at: Vec<[f64; 2]> = (0..face::POINTS).map(|i| on(c, r, 0.0, i as f64 / 60.0)).collect();
                for (ix, r) in [(&LIPS, [18.0, 8.0]), (&MOUTH, [13.0, 4.0])] {
                    for (n, i) in ix.iter().enumerate() {
                        at[*i] = on([240.0, 145.0], r, 0.5, -(n as f64) / 20.0);
                    }
                }
                for (side, x) in [222.0, 258.0].into_iter().enumerate() {
                    for (n, i) in EYES[side].iter().enumerate() {
                        let (from, way) = if side == 0 { (0.5, -1.0) } else { (0.0, 1.0) };
                        at[*i] = on([x, 105.0], [11.0, 6.0], from, way * n as f64 / 16.0);
                    }
                    at[IRIS[side]] = [x, 105.0];
                    for n in 0..4 {
                        at[IRIS[side] + 1 + n] = on([x, 105.0], [4.0, 4.0], 0.0, n as f64 / 4.0);
                    }
                    for (n, i) in BROWS[side].iter().enumerate() {
                        let k = if n < 5 { n } else { 9 - n } as f64 / 4.0;
                        let along = if side == 0 { x - 12.0 + 24.0 * k } else { x + 12.0 - 24.0 * k };
                        at[*i] = [along, if n < 5 { 92.0 } else { 87.0 }];
                    }
                    at[CHEEKS[side]] = [240.0 + (x - 240.0) * 1.4, 122.0];
                }
                at[NOSE] = [240.0, 128.0];
                at[CHIN] = [240.0, 167.0];
                vec![at.into_iter().map(to).flat_map(|p| [(p[0] / 256.0) as f32, (p[1] / 256.0) as f32, 0.0]).collect(), vec![4.0]]
            }
            Model::Regions => {
                assert_eq!(s.shape, [1, 256, 256, 3]);
                let known: [(usize, [f64; 3]); 12] =
                    [(0, GREEN), (1, HAIR), (2, BODY), (3, FACE), (3, FACE.map(|v| v * 0.75)), (3, FACE.map(|v| v * 0.5)), (3, FACE.map(|v| v * 0.3)), (3, LIP), (3, EYE), (4, TOP), (4, TROUSERS), (4, SHOES)];
                let class = |c: &[f32]| {
                    let far = |k: &[f64; 3]| (0..3).map(|i| (k[i] - f64::from(c[i]) * 255.0).powi(2)).sum::<f64>();
                    known.iter().min_by(|a, b| far(&a.1).total_cmp(&far(&b.1))).unwrap().0
                };
                vec![s.input.chunks_exact(3).flat_map(|c| { let k = class(c); (0..6).map(move |i| if i == k { 8.0 } else { 0.0 }) }).collect()]
            }
        }
    }

    fn looked(&self) -> Finder {
        let mut f = self.finder();
        let mut steps = 0;
        while let Some(s) = f.next() {
            assert_eq!(s.input.len(), s.shape.iter().product::<usize>());
            f.answer(&self.answer(&s)).unwrap();
            steps += 1;
            assert!(steps < 100, "it never ends");
        }
        assert_eq!(f.progress(), 1.0);
        f
    }
}

/// Where the head is on a square picture of `side`, by its colours.
fn head(planes: &[f32], side: usize, back: impl Fn(f32) -> f32) -> Option<[f64; 4]> {
    let near = |i: usize, c: [f64; 3]| (0..3).all(|k| (f64::from(back(planes[k * side * side + i])) - c[k]).abs() < 14.0);
    let on: Vec<(f64, f64)> = (0..side * side).filter(|i| near(*i, FACE) || near(*i, HAIR)).map(|i| ((i % side) as f64, (i / side) as f64)).collect();
    let b = on.iter().fold([f64::MAX, f64::MAX, f64::MIN, f64::MIN], |b, p| [b[0].min(p.0), b[1].min(p.1), b[2].max(p.0 + 1.0), b[3].max(p.1 + 1.0)]);
    (on.len() > 20).then(|| [b[0], b[1], b[2], b[1] + (b[2] - b[0]) * HEAD.1[1] / HEAD.1[0]])
}

/// How much of the drawn person's point `p` belongs to `part` of `who`.
fn at(f: &Finder, part: Part, who: Who, b: &Body, p: [f64; 2]) -> f32 {
    f.coverage(&[part], who)((b.x + p[0] * b.size) / WIDE as f64, (b.y + p[1] * b.size) / HIGH as f64)
}

const BODY_AT: [(Part, [f64; 2]); 9] = [
    (Part::Hair, [240.0, 62.0]),
    (Part::FaceSkin, [240.0, 122.0]),
    (Part::Neck, [240.0, 180.0]),
    (Part::Arms, [150.0, 330.0]),
    (Part::Hands, [138.0, 445.0]),
    (Part::Top, [240.0, 300.0]),
    (Part::Trousers, [212.0, 600.0]),
    (Part::Shoes, [212.0, 736.0]),
    (Part::Person, [240.0, 400.0]),
];

#[test]
fn a_parts_text_says_what_and_whose() {
    for p in Part::all() {
        for who in [Who::Everyone, Who::Main, Who::One(3)] {
            assert_eq!(Part::of(&text(p, who)), Some((p, who)));
        }
        assert_eq!(Part::of(p.kind(Who::One(3))), Some((p, Who::Main)), "somebody else's photo has no third person");
        assert_eq!(PARTS[p.index()].0, p);
        assert_eq!(p.made_of().contains(&p), !matches!(p, Part::BodySkin | Part::Clothes));
    }
    assert_eq!(Part::of(" Face Skin ").map(|p| p.0.title()), Some("Face skin".into()));
    for no in ["", "sky", "subject", "red car", "hair, person 0", "hair, person x", "hair, someone"] {
        assert_eq!(Part::of(no), None, "{no}");
    }
}

#[test]
fn everything_of_a_person_is_told_apart() {
    let scene = Scene::one(Lower::Smooth);
    let f = scene.looked();
    let me = &scene.people[0];
    let who = f.people();
    assert!(who.len() == 1 && who[0].main);
    assert!(!who[0].parts.contains(&Part::Beard) && !who[0].parts.contains(&Part::Legs), "{:?}", who[0].parts);
    for (part, p) in BODY_AT {
        assert!(at(&f, part, Who::Everyone, me, p) > 0.85, "{part:?} is {}", at(&f, part, Who::Everyone, me, p));
        for (other, q) in BODY_AT {
            if other != part && part != Part::Person && other != Part::Person {
                assert!(at(&f, part, Who::Everyone, me, q) < 0.15, "{part:?} is where {other:?} is: {}", at(&f, part, Who::Everyone, me, q));
            }
        }
        assert!(at(&f, Part::Person, Who::Main, me, p) > 0.85, "all of them, {part:?} too");
    }
    for (part, p) in [
        (Part::Iris, [222.0, 105.0]),
        (Part::EyeWhites, [215.0, 105.0]),
        (Part::Eyebrows, [258.0, 89.5]),
        (Part::UnderEyes, [222.0, 113.0]),
        (Part::Lips, [240.0, 151.0]),
        (Part::Teeth, [240.0, 145.0]),
    ] {
        assert!(at(&f, part, Who::Everyone, me, p) > 0.6, "{part:?} is {}", at(&f, part, Who::Everyone, me, p));
        assert!(at(&f, part, Who::Everyone, me, [240.0, 122.0]) < 0.05, "{part:?} is on the nose");
    }
    assert!(at(&f, Part::FaceSkin, Who::Everyone, me, [222.0, 105.0]) < 0.3, "the eyes are no skin");
    // two that are made of several
    for p in [Part::Neck, Part::Hands] {
        assert!(at(&f, Part::BodySkin, Who::Everyone, me, BODY_AT.iter().find(|b| b.0 == p).unwrap().1) > 0.85);
    }
    assert!(at(&f, Part::Clothes, Who::Everyone, me, [240.0, 300.0]) > 0.85 && at(&f, Part::Clothes, Who::Everyone, me, [212.0, 736.0]) > 0.85);
    assert!(at(&f, Part::Clothes, Who::Everyone, me, [240.0, 122.0]) < 0.1);
    // nothing of what is around them
    for p in Part::all() {
        assert!(at(&f, p, Who::Everyone, me, [60.0, 60.0]) < 0.02 && at(&f, p, Who::Everyone, me, [240.0, 780.0]) < 0.05, "{p:?}");
    }
}

#[test]
fn what_is_kept_draws_what_was_found() {
    let scene = Scene::one(Lower::Smooth);
    let f = scene.looked();
    let found = f.selected(Part::Top, Who::Main);
    assert_eq!(found.detail.len(), 1);
    let v = component(Part::Top, Who::Main, &found);
    let c: lightcraft_develop::MaskComponent = serde_json::from_value(v).unwrap();
    assert_eq!(c.name.as_deref(), Some("Top"));
    let lightcraft_develop::MaskShape::Prompt { text, seg, detail, .. } = c.shape else { panic!() };
    assert_eq!((text.as_str(), seg, detail), ("top, main person", Some(found.seg.clone()), found.detail.clone()));
    let r = found.detail[0].rect.unwrap();
    assert!(r[1] * HIGH as f64 > 150.0 && r[3] * (HIGH as f64) < 480.0, "only as large as it is: {r:?}");
    assert!(f.selected(Part::Beard, Who::Everyone).is_empty() && f.selected(Part::Top, Who::One(2)).is_empty());
}

#[test]
fn a_shadow_on_the_chin_is_no_beard() {
    let has = |lower| Scene::one(lower).looked().people()[0].parts.contains(&Part::Beard);
    assert!(has(Lower::Beard), "hair is rough");
    assert!(!has(Lower::Shadow), "a shadow is smooth");
}

#[test]
fn several_people_and_only_so_many_close_ups() {
    let people = [(-60.0, 0.36), (30.0, 0.36), (90.0, 0.62), (290.0, 0.36), (370.0, 0.36)].map(|(x, size)| Body { x, y: 200.0, size, lower: Lower::Smooth });
    let scene = Scene { people: people.to_vec(), faces: false };
    let f = scene.looked();
    let who = f.people();
    assert_eq!(who.iter().map(|p| p.main).collect::<Vec<_>>(), [false, false, true, false, false], "from the left, the largest is the main one");
    assert!(who.windows(2).all(|p| p[0].rect[0] < p[1].rect[0]));
    let top = [240.0, 300.0];
    for (i, b) in people.iter().enumerate() {
        assert!(at(&f, Part::Top, Who::Everyone, b, top) > 0.8 && at(&f, Part::Top, Who::One(i + 1), b, top) > 0.8, "{i}");
        assert_eq!(at(&f, Part::Top, Who::Main, b, top) > 0.5, i == 2, "{i}");
    }
    let all = f.selected(Part::Top, Who::Everyone);
    assert_eq!(all.detail.len(), 4, "a mask has room for four");
    assert_eq!(f.selected(Part::Top, Who::One(4)).detail.len(), 1);
    assert!(!who[0].parts.contains(&Part::Iris), "a small face has no single parts");
}

#[test]
fn damaged_answers_are_refused() {
    let scene = Scene::one(Lower::Smooth);
    let mut f = scene.finder();
    let s = f.next().unwrap();
    assert_eq!(s.model, Model::Pose);
    for wrong in [vec![], vec![vec![0.0; 3]; 2], vec![vec![f32::NAN; 17 * 384], vec![0.0; 17 * 512]]] {
        assert!(f.answer(&wrong).is_err());
    }
    // (it still waits for the right one)
    assert_eq!(f.next().unwrap().model, Model::Pose);
    f.answer(&scene.answer(&s)).unwrap();
    assert_eq!(f.next().unwrap().model, Model::Face);
    assert!(f.people().is_empty());
}

#[test]
fn nobody_and_no_picture() {
    assert!(Finder::new(0, 0, vec![], &[]).is_none() && Finder::new(4, 4, vec![0; 3], &[]).is_none() && Finder::new(usize::MAX, 9, vec![0; 3], &[]).is_none());
    let mut f = Finder::new(8, 8, vec![0; 256], &[]).unwrap();
    assert!(f.next().is_none() && f.people().is_empty() && f.selected(Part::Hair, Who::Everyone).is_empty() && f.answer(&[]).is_err());
    // an outline that isn't one, and one of a dog
    let scene = Scene::one(Lower::Smooth);
    let mut v = scene.view();
    v.outlines[0].data.pop();
    assert!(Finder::new(WIDE, HIGH, scene.rgba(), &[v]).unwrap().next().is_none());
    let mut v = scene.view();
    v.outlines[0].label = 16;
    assert!(Finder::new(WIDE, HIGH, scene.rgba(), &[v]).unwrap().next().is_none());
}
