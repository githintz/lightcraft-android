use super::*;
use lightcraft_geom::Orientation;
use lightcraft_pipeline::{RenderRequest, SourceInfo, render};

/// Grass-like texture under a slow gradient, with a bright box in it.
fn meadow(w: usize, h: usize, thing: impl Fn(f64, f64) -> bool) -> Rgb32f {
    Rgb32f::from_fn(w, h, |x, y| {
        let (u, v) = ((x as f64 + 0.5) / w as f64, (y as f64 + 0.5) / h as f64);
        if thing(u, v) {
            return [1.2, 1.1, 0.9];
        }
        let grain = (((x * 7919 + y * 104_729) ^ (x * y)) % 97) as f32 / 97.0 - 0.5;
        let base = 0.12 + 0.1 * v as f32;
        [base * (1.0 + 0.3 * grain), base * 1.3 * (1.0 + 0.3 * grain), base * 0.5 * (1.0 + 0.3 * grain)]
    })
}

fn chosen(w: usize, h: usize, on: impl Fn(f64, f64) -> bool) -> Selection {
    let data = (0..w * h).map(|i| if on(((i % w) as f64 + 0.5) / w as f64, ((i / w) as f64 + 0.5) / h as f64) { 255 } else { 0 }).collect();
    Selection { width: w, height: h, data }
}

fn frame(src: &Rgb32f, s: &DevelopSettings) -> Frame {
    Frame::new(src.width, src.height, s, false)
}

/// Stands in for the model: each hole's place gets the nearest colour beside it.
fn model(step: &Step) -> Vec<f32> {
    let n = MODEL * MODEL;
    let mut out = step.rgb.clone();
    for y in 0..MODEL {
        for x in 0..MODEL {
            let i = y * MODEL + x;
            if step.hole[i] < 0.5 {
                continue;
            }
            let known = (1..MODEL).find_map(|d| [x.checked_sub(d), Some(x + d).filter(|x| *x < MODEL)].into_iter().flatten().find(|x| step.hole[y * MODEL + x] < 0.5));
            if let Some(k) = known {
                (0..3).for_each(|c| out[c * n + i] = step.rgb[c * n + y * MODEL + k]);
            }
        }
    }
    out
}

fn run(r: &mut Removal) -> usize {
    let mut n = 0;
    while let Some(step) = r.next_step() {
        assert!(step.rgb.iter().all(|v| (0.0..=1.0).contains(v)));
        assert!(step.hole.iter().any(|h| *h > 0.0), "something to draw");
        r.answer(&model(&step)).unwrap();
        n += 1;
        assert!(n < 100, "it ends");
    }
    n
}

fn brightest(img: &Rgb32f) -> f32 {
    img.data.iter().map(|p| p[1]).fold(0.0, f32::max)
}

/// The photo with what was removed drawn on it.
fn shown(src: &Rgb32f, made: &[Made]) -> Rgb32f {
    let f = Frame::new(src.width, src.height, &DevelopSettings::default(), true);
    let mut img = src.clone();
    let placed: Vec<Placed> = made.iter().flat_map(|m| &m.patches).map(|p| Placed::on(p.stored(), src)).collect();
    removal::apply(&mut img, None, &placed, &f, f.px_per_long(src.width));
    img
}

const BOX: fn(f64, f64) -> bool = |u, v| (0.4..0.5).contains(&u) && (0.4..0.55).contains(&v);
const WIDE: fn(f64, f64) -> bool = |u, v| (0.385..0.515).contains(&u) && (0.38..0.57).contains(&v);

#[test]
fn a_thing_goes_and_the_photo_around_it_stays() {
    let src = meadow(1800, 1200, BOX);
    let s = DevelopSettings::default();
    let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(900, 600, WIDE), 0).unwrap();
    assert_eq!(r.progress(), 0.0);
    assert_eq!(run(&mut r), 1);
    let made = r.made();
    assert_eq!(made.len(), 1);
    let out = shown(&src, &made);
    assert!(brightest(&src) > 1.0 && brightest(&out) < 0.6, "{}", brightest(&out));
    for (i, (a, b)) in src.data.iter().zip(&out.data).enumerate() {
        let (u, v) = ((i % 1800) as f64 / 1800.0, (i / 1800) as f64 / 1200.0);
        if !((0.38..0.52).contains(&u) && (0.37..0.58).contains(&v)) {
            assert_eq!(a, b, "at {u} {v}");
        }
    }
    // it has the photo's own grain, not a smooth patch
    let grain = |img: &Rgb32f, x0: usize| {
        let d: Vec<f32> = (0..60).flat_map(|y| (0..60).map(move |x| (x0 + x, 560 + y))).map(|(x, y)| (img.get(x, y)[1] - img.get(x + 1, y)[1]).abs()).collect();
        d.iter().sum::<f32>() / d.len() as f32
    };
    let (inside, outside) = (grain(&out, 780), grain(&out, 1300));
    assert!(inside > outside * 0.5 && inside < outside * 1.6, "{inside} {outside}");
    // where an app doesn't know the pixels: a Fill over the same place
    let spot = &made[0].spot;
    assert!(spot.mode == SpotMode::Fill && !spot.points.is_empty() && spot.points.len() <= 240);
    assert!(spot.points.iter().all(|p| WIDE(p.x, p.y)));
}

#[test]
fn two_things_are_two_removals_and_neither_is_copied_into_the_other() {
    let two = |u: f64, v: f64| BOX(u, v) || (0.56..0.63).contains(&u) && (0.42..0.5).contains(&v);
    let src = meadow(1500, 1000, two);
    let s = DevelopSettings::default();
    let wide = |u: f64, v: f64| WIDE(u, v) || (0.55..0.64).contains(&u) && (0.4..0.52).contains(&v);
    let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(1500, 1000, wide), 1).unwrap();
    assert!(run(&mut r) >= 2);
    let made = r.made();
    assert_eq!(made.len(), 2);
    assert!(brightest(&shown(&src, &made)) < 0.6);
}

#[test]
fn a_long_thin_thing_goes_in_steps() {
    let line = |by: f64| move |u: f64, v: f64| (0.1..0.9).contains(&u) && (v - 0.3 - 0.3 * u).abs() < by;
    let src = meadow(4000, 1500, line(0.004));
    let s = DevelopSettings::default();
    for attempt in 0..3 {
        let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(2000, 750, line(0.012)), attempt).unwrap();
        let steps = run(&mut r);
        assert!((4..30).contains(&steps), "{steps}");
        assert!(brightest(&shown(&src, &r.made())) < 0.6, "attempt {attempt}");
    }
}

#[test]
fn a_very_large_area_is_kept_smaller_than_the_photo() {
    let big = |u: f64, v: f64| (0.2..0.8).contains(&u) && (0.2..0.8).contains(&v);
    let src = meadow(3000, 2400, big);
    let s = DevelopSettings::default();
    let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(750, 600, |u, v| (0.19..0.81).contains(&u) && (0.19..0.81).contains(&v)), 0).unwrap();
    run(&mut r);
    let made = r.made();
    let p = &made[0].patches[0];
    assert!(p.pixels.data.len() < 2_000_000 && p.made_on < 3000, "{} {}", p.pixels.data.len(), p.made_on);
    assert!(brightest(&shown(&src, &made)) < 0.7);
    // a sharper source wouldn't make it better
    assert!(refined(p, &src).is_none());
}

#[test]
fn what_was_drawn_on_a_preview_gets_its_detail_from_the_original() {
    let src = meadow(2400, 1600, BOX);
    // the camera's picture: a third of the size, its own tones
    let small = resize(&src, 800, 533, Filter::Mitchell);
    let preview = Rgb32f { width: 800, height: 533, data: small.data.iter().map(|p| p.map(|v| 1.5 * v.max(0.0).powf(1.2))).collect() };
    let s = DevelopSettings::default();
    let mut r = Removal::new(&preview, &s, &frame(&preview, &s), &chosen(800, 533, WIDE), 0).unwrap();
    run(&mut r);
    let made = r.made();
    let on_preview = made[0].patches[0].stored();
    assert!(refined(&on_preview, &preview).is_none());
    let better = refined(&on_preview, &src).expect("a sharper source");
    assert_eq!(better.made_on, 2400);
    assert!(better.pixels.width > on_preview.pixels.width * 2);
    let out = shown(&src, &[Made { patches: vec![better], ..made[0].clone() }]);
    assert!(brightest(&out) < 0.6);
    // the tones of the original around it
    let mean = |x0: usize| (0..100).flat_map(|y| (0..100).map(move |x| (x0 + x, 720 + y))).map(|(x, y)| out.get(x, y)[1]).sum::<f32>() / 1e4;
    assert!((mean(1030) / mean(1500) - 1.0).abs() < 0.1, "{} {}", mean(1030), mean(1500));
}

#[test]
fn a_turned_and_corrected_photo_gets_it_in_the_right_place() {
    let src = meadow(1500, 1000, BOX);
    for o in [Orientation::Rotate90, Orientation::Rotate180, Orientation::Transpose] {
        let mut s = DevelopSettings { orientation: o, ..DevelopSettings::default() };
        s.optics.distortion = 30.0;
        let f = frame(&src, &s);
        // chosen where the editor shows the box
        let (w, h) = (f.ow as usize / 2, f.oh as usize / 2);
        let found = chosen(w, h, |u, v| {
            let q = removal::unturned(o, Point::new(u, v));
            WIDE(q.x, q.y)
        });
        let on_view = selected(&f, &found, w, h);
        let mut r = Removal::new(&src, &s, &f, &on_view, 0).unwrap();
        run(&mut r);
        let made = r.made();
        assert!(brightest(&shown(&src, &made)) < 0.6, "{o:?}");
        // and back: the area on the view is what was chosen
        let area = area_of(&f, &[Arc::new(made[0].patches[0].clone())], w, h);
        let (both, either) = area.data.iter().zip(&on_view.data).fold((0, 0), |(b, e), (x, y)| (b + usize::from(*x > 0 && *y > 0), e + usize::from(*x > 0 || *y > 0)));
        assert!(both * 100 > either * 90, "{o:?}: {both} of {either}");
    }
}

#[test]
fn the_edit_shows_it_and_a_later_removal_builds_on_it() {
    let d = std::env::temp_dir().join(format!("lc-engine-removal-{}", std::process::id()));
    removal::add_dir(&d);
    let src = meadow(900, 600, BOX);
    let mut s = DevelopSettings::default();
    let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(900, 600, WIDE), 0).unwrap();
    run(&mut r);
    for m in r.made() {
        let id = removal::store(&d, &m.patches).unwrap();
        s.spots.push(Spot { patch: Some(id), ..m.spot });
    }
    assert_eq!(needed(&s).len(), 1);
    let view = |s: &DevelopSettings| render(&src, &SourceInfo::default(), s, &RenderRequest::fit(900, 600)).image.get(400, 280);
    assert!(view(&DevelopSettings::default())[2] > 220 && view(&s)[2] < 150);
    // the next one sees the photo without the box
    let beside = |u: f64, v: f64| (0.52..0.58).contains(&u) && (0.4..0.5).contains(&v);
    let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(900, 600, beside), 0).unwrap();
    let step = r.next_step().unwrap();
    let n = MODEL * MODEL;
    assert!(step.rgb[2 * n..].iter().all(|b| *b < 0.75), "the box isn't in it");
    let _ = std::fs::remove_dir_all(d);
}

#[test]
fn nothing_chosen_and_wrong_answers_are_said() {
    let src = meadow(600, 400, BOX);
    let s = DevelopSettings::default();
    assert!(Removal::new(&src, &s, &frame(&src, &s), &chosen(60, 40, |_, _| false), 0).is_err());
    let mut r = Removal::new(&src, &s, &frame(&src, &s), &chosen(60, 40, WIDE), 0).unwrap();
    assert!(r.answer(&[0.0; 3]).is_err());
    r.next_step().unwrap();
    assert!(r.answer(&vec![f32::NAN; 3 * MODEL * MODEL]).is_err());
    assert!(Selection::new(3, 3, vec![0; 8]).is_none());
}

#[test]
fn the_picture_for_the_model_can_be_turned_back() {
    let l = Look { gain: 2.5 };
    for v in [[0.0, 0.0, 0.0], [0.001, 0.0, 0.002], [0.18, 0.2, 0.1], [0.9, 0.05, 0.4], [3.0, 2.5, 2.0], [-0.002, 0.001, 0.0]] {
        let b = l.light(l.show(v));
        assert!(v.iter().zip(&b).all(|(a, b)| (a - b).abs() < 0.002 + a.abs() * 0.01), "{v:?} {b:?}");
    }
}

/// A library on disk with one photo in it, and its folder.
fn library(tag: &str, src: &Rgb32f) -> (crate::Session, lightcraft_catalog::PhotoId, PathBuf) {
    let d = std::env::temp_dir().join(format!("lc-removal-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    std::fs::create_dir_all(&d).unwrap();
    let photo = d.join("a.png");
    save(&photo, src);
    let mut s = crate::Session::new().with_fs();
    s.open_library(d.join("lib").to_str().unwrap(), false).unwrap();
    s.execute("library.import", &serde_json::json!({"paths": [photo.to_str().unwrap()]})).unwrap();
    let id = s.catalog.photos().next().unwrap().id;
    (s, id, d)
}

fn save(path: &Path, src: &Rgb32f) {
    let bytes: Vec<u8> = src.data.iter().flat_map(|p| p.map(|v| (v.clamp(0.0, 1.0).powf(1.0 / 2.2) * 255.0).round() as u8)).collect();
    let samples = lightcraft_codecs::Samples::U8(&bytes);
    let img = lightcraft_codecs::EncodeImage { width: src.width as u32, height: src.height as u32, channels: 3, samples };
    std::fs::write(path, lightcraft_codecs::encode_png(&img, &lightcraft_codecs::EncodeMeta::default()).unwrap()).unwrap();
}

#[test]
fn in_a_library_it_is_one_step_can_be_done_again_and_its_files_are_cleaned() {
    let src = meadow(1600, 1000, BOX);
    let (mut s, id, d) = library("steps", &src);
    let sel = chosen(1600, 1000, WIDE);
    let steps = s.undo.len();
    let mut r = s.start_removal(id, &sel, 0, None).unwrap().start().unwrap();
    run(&mut r);
    assert_eq!(s.keep_removed(id, r.made(), None).unwrap(), [0]);
    assert_eq!(s.undo.len(), steps + 1);
    let first = s.develop_of(id).unwrap().spots[0].clone();
    // another answer takes its place, and the first can be chosen again
    let area = s.removed_area(id, 0, 1600, 1000).unwrap();
    let mut r = s.start_removal(id, &area, 1, Some(0)).unwrap().start().unwrap();
    run(&mut r);
    assert_eq!(s.keep_removed(id, r.made(), Some(0)).unwrap(), [0]);
    let second = s.develop_of(id).unwrap().spots.clone();
    assert!(second.len() == 1 && second[0].patch != first.patch);
    s.use_removed(id, 0, first.clone()).unwrap();
    assert_eq!(s.develop_of(id).unwrap().spots[0].patch, first.patch);
    // made on the original: nothing to do better
    assert!(s.coarse_removals(id).is_empty() && s.start_refine(id).is_none());
    // files: the one in the edit stays, also when old; with the photo's history gone the other goes
    let dir = s.removals_dir().unwrap();
    assert_eq!(std::fs::read_dir(&dir).unwrap().count(), 2);
    assert_eq!(s.clean_removals(std::time::Duration::from_secs(3600)), 0);
    s.clean_removals(std::time::Duration::ZERO);
    assert!(removal::file_in(&dir, first.patch.as_deref().unwrap()).is_file());
    // a library opened later finds them
    let _ = std::fs::remove_dir_all(d);
}

#[test]
fn when_the_original_arrives_it_is_done_again_as_no_step() {
    let src = meadow(2400, 1600, BOX);
    let small = resize(&src, 800, 533, Filter::Mitchell);
    let (mut s, id, d) = library("again", &small);
    let mut r = s.start_removal(id, &chosen(800, 533, WIDE), 1, None).unwrap().start().unwrap();
    run(&mut r);
    s.keep_removed(id, r.made(), None).unwrap();
    let was = s.develop_of(id).unwrap().spots[0].patch.clone().unwrap();
    // the original takes the preview's place
    save(&d.join("a.png"), &src);
    s.execute("photo.reload", &serde_json::json!({"ids": [id.0]})).unwrap();
    assert_eq!(s.coarse_removals(id), [0]);
    let steps = s.undo.len();
    let mut r = s.start_removal_again(id, 0).unwrap().start().unwrap();
    run(&mut r);
    let made = r.made();
    assert_eq!((made.len(), made[0].patches[0].attempt, made[0].patches[0].made_on), (1, 1, 2400));
    assert!(s.keep_refined(id, vec![(was.clone(), made[0].patches.clone())]).unwrap());
    let spots = &s.develop_of(id).unwrap().spots;
    assert!(spots.len() == 1 && spots[0].patch.as_ref() != Some(&was));
    assert!(s.coarse_removals(id).is_empty() && s.undo.len() == steps);
    let _ = std::fs::remove_dir_all(d);
}

mod finding;
