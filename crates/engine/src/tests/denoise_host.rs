//! AI denoise with a model the app runs itself (the phone's): what the zoomed view shows is cleaned first.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use serde_json::{Value, json};

use crate::Session;
use crate::denoise::HostTile;
use crate::pipeline::PixelWindow;
use crate::tests_xmp::temp_dir;
use lightcraft_catalog::PhotoId;
use lightcraft_geom::Orientation;

/// A stand-in for the app's model: the cell's colours, a fifth darker. It stops after `allowed` tiles until more are.
struct Runner {
    allowed: Mutex<usize>,
    more: Condvar,
    runs: AtomicUsize,
    broken: AtomicBool,
}

impl Runner {
    fn new(allowed: usize) -> Arc<Runner> {
        Arc::new(Runner { allowed: Mutex::new(allowed), more: Condvar::new(), runs: AtomicUsize::new(0), broken: AtomicBool::new(false) })
    }

    fn allow(&self, n: usize) {
        *self.allowed.lock().unwrap() = n;
        self.more.notify_all();
    }

    fn tile(self: &Arc<Self>) -> HostTile {
        let me = self.clone();
        Arc::new(move |input: &[f32]| {
            let n = me.runs.fetch_add(1, Ordering::Relaxed);
            let mut allowed = me.allowed.lock().unwrap();
            while n >= *allowed {
                allowed = me.more.wait_timeout(allowed, Duration::from_secs(60)).unwrap().0;
            }
            if me.broken.load(Ordering::Relaxed) {
                return Err("the phone ran out of memory".into());
            }
            let t = ((input.len() / 4) as f64).sqrt() as usize;
            let (plane, side) = (t * t, 2 * t);
            let mut out = vec![0f32; 3 * side * side];
            for y in 0..side {
                for x in 0..side {
                    let i = (y / 2) * t + x / 2;
                    for (c, v) in [input[i], (input[plane + i] + input[2 * plane + i]) / 2.0, input[3 * plane + i]].into_iter().enumerate() {
                        out[c * side * side + y * side + x] = v * 0.8;
                    }
                }
            }
            Ok(out)
        })
    }
}

/// A raw photo with a border the photo leaves out, taken with the camera turned.
fn turned_dng(orientation: Orientation) -> Vec<u8> {
    use lightcraft_raw::*;
    let (w, h) = (700usize, 520usize);
    let data: Vec<u16> = (0..w * h).map(|i| (1200.0 + 1500.0 * ((i % w) as f64 / 90.0).sin() + 7.0 * (i / w) as f64 + 1600.0) as u16).collect();
    let raw = RawImage {
        format: RawFormat::Dng,
        width: w,
        height: h,
        cpp: 1,
        data: RawData::U16(data),
        cfa: Some(Cfa::bayer("GRBG").unwrap()),
        bits: 14,
        black: BlackLevel::uniform(256.0),
        white: vec![16000.0],
        active_area: Rect::new(0, 0, w, h),
        crop: Rect::new(12, 8, 660, 500),
        orientation,
        color: ColorData {
            illuminant: [17, 21],
            color_matrix: [
                Some(lightcraft_color::Mat3([[0.9, 0.2, -0.15], [-0.3, 1.25, 0.08], [0.02, -0.12, 0.85]])),
                Some(lightcraft_color::Mat3([[0.7, 0.3, -0.1], [-0.35, 1.3, 0.1], [0.05, -0.2, 1.0]])),
            ],
            as_shot_neutral: Some([0.5, 1.0, 0.7]),
            ..Default::default()
        },
        wb_multipliers: None,
        linearized: false,
        pixel_aspect: 1.0,
        opcodes: OpcodeLists::default(),
        metadata: Default::default(),
        lens_metadata: Default::default(),
    };
    write_dng(&raw, &DngWriteOptions::default()).unwrap()
}

struct Setup {
    dir: PathBuf,
    s: Session,
    id: PhotoId,
    runner: Arc<Runner>,
}

fn setup(tag: &str, orientation: Orientation, allowed: usize, show: bool) -> Setup {
    let dir = temp_dir(tag);
    let file = dir.join("photo.dng");
    std::fs::write(&file, turned_dng(orientation)).unwrap();
    let mut s = Session::new().with_fs();
    s.open_library(dir.join("library"), false).unwrap();
    s.execute("library.import", &json!({"paths": [file.to_string_lossy()]})).unwrap();
    let id = s.catalog.photos().next().unwrap().id;
    s.execute("library.select", &json!({"ids": [id.0]})).unwrap();
    let runner = Runner::new(usize::MAX);
    s.set_denoise_host(dir.join("models"), super::denoise::manifest("stand-in"), runner.tile(), show);
    assert!(!s.denoise_host_ready());
    std::fs::create_dir_all(dir.join("models/stand-in")).unwrap();
    std::fs::write(dir.join("models/stand-in/model.onnx"), "a stand-in").unwrap();
    s.denoise_host_changed();
    assert!(s.denoise_host_ready());
    runner.allow(allowed);
    Setup { dir, s, id, runner }
}

impl Setup {
    fn pump(&mut self, until: impl Fn(&Value) -> bool) -> Value {
        let end = Instant::now() + Duration::from_secs(60);
        loop {
            let r = self.s.execute("denoise.pump", &json!({"pace": "full"})).unwrap();
            if until(&r) {
                return r;
            }
            assert!(Instant::now() < end, "{}", self.s.execute("denoise.status", &json!({"id": self.id.0})).unwrap());
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    /// A zoomed view's window, `(x, y)` in 0..1 of the view.
    fn window(&mut self, x: f64, y: f64) -> Vec<[u8; 4]> {
        let p = self.s.catalog.photo(self.id).unwrap();
        let (w, h) = if p.width > p.height { (3000, 2273) } else { (2273, 3000) };
        let window = PixelWindow { x: (x * w as f64) as usize, y: (y * h as f64) as usize, w: 300, h: 240 };
        let r = self.s.region_job(self.id, w, h, window, true).unwrap().run();
        self.s.accept(&r);
        r.rendered.unwrap().image.data
    }

    fn amount(&mut self, v: f64) {
        self.s.execute("develop.set", &json!({"control": "enhance.denoise", "value": v})).unwrap();
    }
}

impl Drop for Setup {
    fn drop(&mut self) {
        self.runner.allow(usize::MAX);
        let _ = std::fs::remove_dir_all(&self.dir);
    }
}

fn apart(a: &[[u8; 4]], b: &[[u8; 4]]) -> f64 {
    let sum: u64 = a.iter().zip(b).flat_map(|(a, b)| (0..3).map(move |c| u64::from(a[c].abs_diff(b[c])))).sum();
    sum as f64 / (a.len() * 3) as f64
}

#[test]
fn what_the_zoomed_view_shows_is_cleaned_first_and_stays_the_same_when_the_rest_is_done() {
    for (n, orientation) in [Orientation::Normal, Orientation::Rotate90, Orientation::Rotate270, Orientation::Rotate180].into_iter().enumerate() {
        let mut x = setup(&format!("hostpart{n}"), orientation, 0, true);
        let here = (0.75, 0.7);
        let plain = x.window(here.0, here.1);
        let plain_far = x.window(0.05, 0.05);
        x.amount(100.0);
        assert_eq!(apart(&x.window(here.0, here.1), &plain), 0.0, "nothing is cleaned yet");
        x.pump(|r| !r["running"].is_null());
        let _ = x.window(here.0, here.1);
        // a few of the 48 tiles are enough for the window
        x.runner.allow(9);
        let before = x.s.denoise.generation;
        let end = Instant::now() + Duration::from_secs(60);
        while x.s.denoise.generation == before {
            assert!(Instant::now() < end, "no part was shown for {orientation:?}");
            x.pump(|_| true);
            std::thread::sleep(Duration::from_millis(5));
        }
        let part = x.window(here.0, here.1);
        assert!(apart(&part, &plain) > 5.0, "{orientation:?}: the window shows the cleaned part");
        // (drawn by a graphics chip or its stand-in, one value in 200,000 may round the other way)
        assert!(apart(&x.window(0.05, 0.05), &plain_far) < 1e-4, "the rest is as it was");
        assert!(x.s.media.denoise.spec(x.id).is_none(), "the photo isn't ready yet");
        let _ = x.window(here.0, here.1);
        // half the amount is half the way
        x.amount(50.0);
        let half = x.window(here.0, here.1);
        assert!(apart(&half, &plain) > 1.5 && apart(&half, &part) > 1.5);
        x.amount(100.0);
        x.runner.allow(usize::MAX);
        x.pump(|r| r["ready"] == 1);
        let src = x.s.media.full_source(x.id).expect("the full-size source is still there");
        assert!(src.denoised.is_some() && src.part.is_none(), "the whole cleaned picture is beside it without loading it again");
        let whole = x.window(here.0, here.1);
        assert!(apart(&whole, &part) < 0.6, "{orientation:?}: {} apart", apart(&whole, &part));
        // and what is loaded from the saved picture is the same
        x.s.media.forget(x.id);
        let again = x.window(here.0, here.1);
        assert!(apart(&whole, &again) < 0.6, "{orientation:?}: {} apart", apart(&whole, &again));
        assert!(apart(&x.window(0.05, 0.05), &plain_far) > 5.0);
    }
}

#[test]
fn without_room_for_parts_the_photo_is_cleaned_whole() {
    let mut x = setup("hostwhole", Orientation::Rotate90, usize::MAX, false);
    let plain = x.window(0.4, 0.4);
    x.amount(75.0);
    let r = x.pump(|r| r["ready"] == 1);
    assert!(r["running"].is_null());
    assert!(x.s.media.full_source(x.id).is_none(), "it is loaded again with the cleaned picture");
    assert!(apart(&x.window(0.4, 0.4), &plain) > 3.0);
}

#[test]
fn a_model_that_fails_says_why_and_the_photo_stays_as_it_is() {
    let mut x = setup("hostbroken", Orientation::Normal, usize::MAX, true);
    let plain = x.window(0.4, 0.4);
    x.runner.broken.store(true, Ordering::Relaxed);
    x.amount(75.0);
    x.pump(|_| true);
    let id = x.id.0;
    let end = Instant::now() + Duration::from_secs(60);
    let state = loop {
        x.pump(|_| true);
        let v = x.s.execute("denoise.status", &json!({"id": id})).unwrap()["photo"].clone();
        if v["state"] == "failed" {
            break v;
        }
        assert!(Instant::now() < end, "{v}");
        std::thread::sleep(Duration::from_millis(10));
    };
    assert!(state["why"].as_str().unwrap().contains("ran out of memory"), "{state}");
    assert_eq!(apart(&x.window(0.4, 0.4), &plain), 0.0);
}

/// Without the model's file nothing else is used in its place, and an export says so instead of coming out noisy.
#[test]
fn without_the_model_a_photo_says_so() {
    let mut x = setup("hostmissing", Orientation::Normal, usize::MAX, true);
    std::fs::remove_file(x.dir.join("models/stand-in/model.onnx")).unwrap();
    x.s.denoise_host_changed();
    assert!(!x.s.denoise_host_ready());
    x.amount(75.0);
    let pin = x.s.develop_of(x.id).unwrap().enhance.denoise_model.clone();
    assert_eq!(pin, x.s.denoise_host_pin(), "the photo gets the model it will be cleaned with");
    for _ in 0..5 {
        x.pump(|r| r["running"].is_null());
    }
    assert_eq!(x.runner.runs.load(Ordering::Relaxed), 0);
    let (p, d) = (x.s.catalog.photo(x.id).unwrap().clone(), x.s.develop_of(x.id).unwrap());
    let why = x.s.denoise_for_settings(&p, &d, true).err().expect("it can't be made");
    assert!(why.contains("isn't here yet"), "{why}");
}
