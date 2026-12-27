use super::*;
use crate::{RenderRequest, SourceInfo, render};
use lightcraft_develop::{Spot, SpotMode};

fn photo(w: usize, h: usize) -> Rgb32f {
    Rgb32f::from_fn(w, h, |x, y| {
        let (u, v) = (x as f32 / w as f32, y as f32 / h as f32);
        [0.1 + 0.5 * u, 0.15 + 0.4 * v, 0.2 + 0.2 * (1.0 - u) + 0.02 * (u * 40.0).sin()]
    })
}

/// A patch over the middle of `src`: red in the hole, the photo's own around it.
fn made(src: &Rgb32f) -> Patch {
    let (rect, around) = ([0.4, 0.3, 0.6, 0.5], [0.3, 0.2, 0.7, 0.6]);
    let (w, h) = ((src.width as f64 * 0.2).round() as usize, (src.height as f64 * 0.2).round() as usize);
    let hole = |u: f64, v: f64| (0.45..0.55).contains(&u) && (0.35..0.45).contains(&v);
    let at = |x: usize, y: usize| (rect[0] + 0.2 * (x as f64 + 0.5) / w as f64, rect[1] + 0.2 * (y as f64 + 0.5) / h as f64);
    let mut alpha = Plane::new(w, h);
    let mut pixels = Rgb32f::new(w, h);
    for y in 0..h {
        for x in 0..w {
            let (u, v) = at(x, y);
            let inside = hole(u, v);
            alpha.set(x, y, if inside { 1.0 } else { 0.0 });
            pixels.set(x, y, if inside { [0.7, 0.1, 0.1] } else { src.sample_bilinear((u * src.width as f64) as f32, (v * src.height as f64) as f32) });
        }
    }
    let reference = surroundings(src, around, |u, v| !(0.44..0.56).contains(&u) || !(0.34..0.46).contains(&v));
    Patch { rect, pixels, alpha, around, reference, made_on: src.width.max(src.height), limit: 8000, attempt: 1 }
}

fn folder(name: &str) -> PathBuf {
    let d = std::env::temp_dir().join(format!("lc-removal-{name}-{}", std::process::id()));
    add_dir(&d);
    d
}

fn with(id: &str) -> DevelopSettings {
    let spot = Spot { mode: SpotMode::Fill, points: vec![Point::new(0.5, 0.4)], size: 0.05, patch: Some(id.into()), ..Spot::default() };
    DevelopSettings { spots: vec![spot], ..DevelopSettings::default() }
}

fn near(a: [f32; 3], b: [f32; 3], by: f32) -> bool {
    a.iter().zip(&b).all(|(a, b)| (a - b).abs() <= by)
}

#[test]
fn a_file_gives_back_the_pixels_within_a_fine_step() {
    let p = made(&photo(400, 300));
    let q = Patch::decode(&p.encode()).unwrap();
    assert_eq!((q.rect, q.around, q.made_on, q.limit), (p.rect, p.around, p.made_on, p.limit));
    assert_eq!(q.reference, p.reference);
    assert_eq!(q.alpha, p.alpha);
    for (a, b) in p.pixels.data.iter().zip(&q.pixels.data) {
        assert!(near(*a, *b, 0.004), "{a:?} {b:?}");
    }
    // the sign of noise around black stays
    assert!(decode_tone(encode_tone(-0.002)) < 0.0 && (decode_tone(encode_tone(-0.002)) + 0.002).abs() < 1e-4);
    assert_eq!(decode_tone(encode_tone(0.0)), 0.0);
    assert_eq!(p.stored(), q);
    assert_eq!(q.stored(), q, "written again it stays the same");
}

#[test]
fn a_damaged_file_is_no_patch() {
    let bytes = made(&photo(200, 150)).encode();
    assert!(Patch::decode(&[]).is_none());
    for cut in [5, HEADER - 1, HEADER, bytes.len() / 2, bytes.len() - 1] {
        assert!(Patch::decode(&bytes[..cut]).is_none(), "cut at {cut}");
    }
    let mut huge = bytes.clone();
    huge[8..12].copy_from_slice(&u32::MAX.to_le_bytes());
    assert!(Patch::decode(&huge).is_none());
    let mut nan = bytes;
    nan[28..36].copy_from_slice(&f64::NAN.to_le_bytes());
    assert!(Patch::decode(&nan).is_none());
    assert!(get("../../etc/passwd").is_none() && !is_id("ABCDEF0123456789ABCDEF0123456789"));
}

#[test]
fn a_file_can_hold_several_pieces_of_one_thing() {
    let src = photo(200, 150);
    let (one, mut other) = (made(&src), made(&src));
    other.attempt += 3;
    let bytes = encode(&[one.clone(), other.clone()]);
    let back = decode(&bytes).unwrap();
    assert_eq!((back.len(), back[0].attempt, back[1].attempt), (2, one.attempt, other.attempt));
    // a single one is written as it always was
    assert_eq!(decode(&one.encode()).unwrap().len(), 1);
    for cut in [0, 8, 11, 14, bytes.len() / 2, bytes.len() - 1] {
        assert!(decode(&bytes[..cut]).is_none(), "cut at {cut}");
    }
    let mut more = bytes;
    more.push(0);
    assert!(decode(&more).is_none(), "nothing may follow");
}

#[test]
fn a_changed_file_isnt_used() {
    let d = folder("changed");
    let src = photo(200, 150);
    let id = store(&d, &[made(&src)]).unwrap();
    let mut other = made(&src);
    other.pixels.data[10] = [9.0; 3];
    std::fs::write(file_in(&d, &id), other.encode()).unwrap();
    assert!(get(&id).is_none());
    let _ = std::fs::remove_dir_all(d);
}

#[test]
fn it_stays_in_place_however_the_photo_is_turned() {
    for o in (1..=8).map(Orientation::from_exif) {
        let p = Point::new(0.2, 0.7);
        let q = unturned(o, turned(o, p));
        assert!((q.x - p.x).abs() < 1e-12 && (q.y - p.y).abs() < 1e-12);
        // as the image itself is turned
        let mut img = Rgb32f::new(20, 10);
        img.set(3, 7, [1.0; 3]);
        let t = img.oriented(o);
        let at = turned(o, Point::new(3.5 / 20.0, 7.5 / 10.0));
        assert_eq!(t.get((at.x * t.width as f64) as usize, (at.y * t.height as f64) as usize), [1.0; 3], "{o:?}");
    }
    let d = folder("turned");
    let src = photo(400, 300);
    let id = store(&d, &[made(&src)]).unwrap();
    for o in (1..=8).map(Orientation::from_exif) {
        let s = DevelopSettings { orientation: o, ..with(&id) };
        let frame = Frame::new(400, 300, &s, true);
        let (w, h) = (frame.ow as usize, frame.oh as usize);
        let mut img = frame.sample(&src, w, h);
        let plain = img.clone();
        apply(&mut img, None, &placed(&src, &s), &frame, frame.px_per_long(w));
        let at = |u: f64, v: f64| {
            let q = turned(o, Point::new(u, v));
            ((q.x * w as f64) as usize, (q.y * h as f64) as usize)
        };
        let (x, y) = at(0.5, 0.4);
        assert!(near(img.get(x, y), [0.7, 0.1, 0.1], 0.005), "{o:?} {:?}", img.get(x, y));
        let (x, y) = at(0.42, 0.32);
        assert_eq!(img.get(x, y), plain.get(x, y), "{o:?}: around it nothing changes");
    }
    let _ = std::fs::remove_dir_all(d);
}

#[test]
fn on_its_own_photo_it_goes_back_as_it_was_and_on_a_preview_it_takes_its_tones() {
    let src = photo(800, 600);
    let p = made(&src);
    assert!(fit(&p, &src).is_none());
    // the same photo, smaller
    let half = Rgb32f::from_fn(400, 300, |x, y| {
        let q = [(0, 0), (1, 0), (0, 1), (1, 1)].map(|(i, j)| src.get(2 * x + i, 2 * y + j));
        std::array::from_fn(|c| q.iter().map(|q| q[c]).sum::<f32>() / 4.0)
    });
    assert!(fit(&p, &half).is_none());
    // a camera's picture of it: more contrast, brighter
    let tone = |v: f32| 1.7 * v.powf(1.35);
    let jpeg = Rgb32f { width: 400, height: 300, data: half.data.iter().map(|c| c.map(tone)).collect() };
    let f = fit(&p, &jpeg).expect("another picture");
    for v in [[0.3, 0.3, 0.3], [0.5, 0.2, 0.3]] {
        let (got, want) = (f.apply(v, 0.5, 0.5), v.map(tone));
        assert!(got.iter().zip(&want).all(|(g, w)| (g / w - 1.0).abs() < 0.12), "{got:?} {want:?}");
    }
}

#[test]
fn edits_work_on_the_kept_pixels_and_without_the_file_it_is_a_fill() {
    let d = folder("render");
    let src = photo(400, 300);
    let id = store(&d, &[made(&src)]).unwrap();
    let (info, req) = (SourceInfo::default(), RenderRequest::fit(400, 300));
    let at = |s: &DevelopSettings| render(&src, &info, s, &req).image.get(200, 120);
    let plain = at(&with(&id));
    assert!(plain[0] > 180 && plain[1] < 110, "{plain:?}");
    let mut dark = with(&id);
    dark.light.exposure = -2.0;
    assert!(at(&dark)[0] < plain[0] / 2 + 20);
    let mut faint = with(&id);
    faint.spots[0].opacity = 0.0;
    assert_eq!(at(&faint), at(&DevelopSettings::default()));
    // no file: today's Fill, as an app that doesn't know the pixels shows it
    let missing = with(&"0".repeat(32));
    let mut fill = missing.clone();
    fill.spots[0].patch = None;
    assert_eq!(at(&missing), at(&fill));
    // a part of the view shows the same as the whole
    let whole = render(&src, &info, &with(&id), &req).image;
    let part = render(&src, &info, &with(&id), &RenderRequest { window: Some(crate::PixelWindow { x: 150, y: 80, w: 90, h: 70 }), ..req }).image;
    for (x, y) in [(0, 0), (50, 40), (89, 69), (30, 25)] {
        let (a, b) = (whole.get(150 + x, 80 + y), part.get(x, y));
        assert!((0..3).all(|c| a[c].abs_diff(b[c]) <= 2), "{x},{y}: {a:?} {b:?}");
    }
    let _ = std::fs::remove_dir_all(d);
}

#[test]
fn an_edit_without_kept_pixels_is_written_as_before() {
    let s = DevelopSettings { spots: vec![Spot { points: vec![Point::new(0.5, 0.5)], ..Spot::default() }], ..DevelopSettings::default() };
    assert!(!serde_json::to_string(&s).unwrap().contains("patch"));
    let id = "0123456789abcdef0123456789abcdef";
    let back: DevelopSettings = serde_json::from_str(&serde_json::to_string(&with(id)).unwrap()).unwrap();
    assert_eq!(back.spots[0].patch.as_deref(), Some(id));
}
