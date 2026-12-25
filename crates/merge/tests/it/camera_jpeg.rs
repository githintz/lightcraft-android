//! A raw nobody can decode (Nikon's High Efficiency NEF) is merged from the camera's JPEG in it.

use lightcraft_codecs::encode::{ChromaSubsampling, EncodeImage, EncodeMeta, Samples, encode_jpeg};
use lightcraft_geom::Orientation;
use lightcraft_merge::frame::{load_camera_picture, load_frame};
use lightcraft_merge::hdr::{Deghost, HdrOptions, merge_hdr};
use lightcraft_merge::{DngSamples, no_progress, write_linear_dng};
use craft_tiff::{ByteOrder, IfdBuilder, ImageData, TiffWriter, Value};

/// A NEF as the Z 8 writes it in High Efficiency: a JPEG XS strip, and a `w` × `h` JPEG of the photo beside it;
/// 1/50 s, f/8, ISO 200, turned 90° clockwise.
fn he_nef(w: u32, h: u32) -> Vec<u8> {
    let rgb: Vec<u8> = (0..w * h).flat_map(|i| [(i % w * 255 / w) as u8, 128, 64]).collect();
    he_nef_of(w, h, &rgb, 50)
}

/// The same with the picture `rgb`, taken at 1/`shutter` s.
fn he_nef_of(w: u32, h: u32, rgb: &[u8], shutter: u32) -> Vec<u8> {
    let jpeg = encode_jpeg(&EncodeImage::new(w, h, 3, Samples::U8(rgb)), 95, ChromaSubsampling::default(), &EncodeMeta::default()).unwrap();
    let mut strip = vec![0xff, 0x10, 0xff, 0x50, 0x00, 0x22];
    strip.resize(64, 0);
    let image = |kind: u32, w: u32, h: u32, compression: u16, data: Vec<u8>| {
        let mut ifd = IfdBuilder::new();
        ifd.set(254, Value::Long(vec![kind]));
        ifd.set(256, Value::Long(vec![w]));
        ifd.set(257, Value::Long(vec![h]));
        ifd.set(259, Value::Short(vec![compression]));
        ifd.set_image(ImageData::Strips { rows_per_strip: h, strips: vec![data] });
        ifd
    };
    let mut raw = image(0, 8, 8, 34713, strip);
    raw.set(258, Value::Short(vec![14]));
    raw.set(262, Value::Short(vec![32803]));
    raw.set(33421, Value::Short(vec![2, 2]));
    raw.set(33422, Value::Byte(vec![2, 1, 1, 0]));
    let mut preview = image(1, w, h, 7, jpeg);
    preview.set(258, Value::Short(vec![8, 8, 8]));
    preview.set(262, Value::Short(vec![6]));
    preview.set(277, Value::Short(vec![3]));
    let mut exif = IfdBuilder::new();
    exif.set(33434, Value::Rational(vec![(1, shutter)]));
    exif.set(33437, Value::Rational(vec![(8, 1)]));
    exif.set(34855, Value::Short(vec![200]));
    let mut ifd0 = IfdBuilder::new();
    ifd0.set(271, Value::Ascii("NIKON CORPORATION".into()));
    ifd0.set(272, Value::Ascii("NIKON Z 8".into()));
    ifd0.set(274, Value::Short(vec![6]));
    ifd0.set_child(34665, exif);
    ifd0.add_sub_ifd(raw);
    ifd0.add_sub_ifd(preview);
    TiffWriter::new(ByteOrder::Little, false).write(&[ifd0]).unwrap()
}

#[test]
fn a_high_efficiency_nef_is_merged_from_the_cameras_jpeg() {
    let bytes = he_nef(2400, 1600);
    assert!(matches!(lightcraft_raw::decode(&bytes), Err(lightcraft_raw::RawError::Unsupported(_))), "the raw itself can't be decoded");
    let full = load_frame(&bytes, None, false, false).unwrap();
    assert_eq!((full.width(), full.height(), full.raw, full.orientation), (2400, 1600, false, Orientation::from_exif(6)));
    let ev = (200.0f64 / 50.0 / 64.0).log2();
    assert!((full.exposure.unwrap() - ev).abs() < 1e-6, "the raw's own exposure: {:?}", full.exposure);
    let small = load_frame(&bytes, Some(1024), true, true).unwrap();
    assert_eq!((small.width(), small.height(), small.orientation), (683, 1024, Orientation::Normal));
}

#[test]
fn a_preview_takes_the_cameras_picture_and_leaves_the_raw_data_alone() {
    let mut bytes = he_nef(2400, 1600);
    // the raw data never downloaded
    let at = bytes.windows(4).position(|w| w == [0xff, 0x10, 0xff, 0x50]).unwrap();
    bytes[at..at + 64].fill(0);
    let f = load_camera_picture(&bytes, Some(1024), true).unwrap();
    assert_eq!((f.width(), f.height(), f.raw, f.orientation), (683, 1024, false, Orientation::Normal));
    assert!((f.exposure.unwrap() - (200.0f64 / 50.0 / 64.0).log2()).abs() < 1e-6);
    // a thumbnail isn't enough, and a plain JPEG is no raw
    assert!(load_camera_picture(&he_nef(640, 424), Some(1024), true).is_none());
    assert!(load_camera_picture(&[0xff, 0xd8, 0xff, 0xd9], Some(1024), true).is_none());
}

#[test]
fn a_thumbnail_does_not_stand_in_for_the_photo() {
    let err = load_frame(&he_nef(640, 424), None, false, false).unwrap_err().to_string();
    assert!(err.contains("High Efficiency"), "{err}");
}

/// Light from 6 stops under grey to 4 over it, in a few colours.
fn light(x: u32, y: u32, w: u32, h: u32) -> [f32; 3] {
    let v = 0.18 * (x as f32 / w as f32 * 10.0 - 6.0).exp2();
    let tint = [[1.0, 1.0, 1.0], [1.0, 0.8, 0.6], [0.7, 0.9, 1.0], [0.8, 1.0, 0.7]][(y * 4 / h) as usize];
    tint.map(|t| v * t)
}

/// The picture a camera makes of `light` at `k` times the exposure: its tone curve, then 8-bit sRGB.
fn camera_picture(w: u32, h: u32, k: f32) -> Vec<u8> {
    let knots = lightcraft_color::camera_curve::knots();
    let shown = |x: f32| {
        let i = knots.partition_point(|p| p[0] < x);
        let (a, Some(b)) = (if i == 0 { [0.0; 2] } else { knots[i - 1] }, knots.get(i)) else { return 1.0 };
        a[1] + (b[1] - a[1]) * (x - a[0]) / (b[0] - a[0])
    };
    let mut rgb = Vec::with_capacity((w * h * 3) as usize);
    for i in 0..w * h {
        let c = light(i % w, i / w, w, h).map(|v| v * k);
        let y = 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
        rgb.extend(c.map(|v| (lightcraft_color::transfer::linear_to_srgb((v * shown(y) / y).min(1.0)) * 255.0).round() as u8));
    }
    rgb
}

/// The camera's tone curve is in the picture that stands in for a raw. With it taken out a bracket's shots agree about
/// the light, and merged they are the scene's.
#[test]
fn the_cameras_curve_is_taken_out_of_a_picture_that_stands_for_a_raw() {
    let (w, h) = (1600u32, 400u32);
    let nef = |k: f32| he_nef_of(w, h, &camera_picture(w, h, k), (200.0 / k) as u32);
    let off = |img: &lightcraft_raster::Rgb32f, k: f32, stops: std::ops::Range<f32>| {
        let mut worst = 0.0f32;
        for y in [50usize, 150, 250, 350] {
            for x in (8..w as usize - 8).step_by(16) {
                let ev = x as f32 / w as f32 * 10.0 - 6.0;
                if stops.contains(&ev) {
                    let (a, b) = (img.get(x, y), light(x as u32, y as u32, w, h));
                    worst = (0..3).map(|c| (a[c] / (b[c] * k)).log2().abs()).fold(worst, f32::max);
                }
            }
        }
        worst
    };
    let frames = [0.25, 1.0, 4.0].map(|k| load_frame(&nef(k), None, false, false).unwrap());
    assert!(frames.iter().all(|f| f.camera_curve && f.display_referred));
    let r = merge_hdr(frames.into(), &HdrOptions { align: false, deghost: Deghost::Low }, &no_progress).unwrap();
    assert!(r.ev.iter().zip([-2.0, 0.0, 2.0]).all(|(a, b)| (a - b).abs() < 0.05), "the shots agree about their exposure: {:?}", r.ev);
    // two stops of light above what one shot holds, coloured lights whose one channel is clipped in it among them
    let worst = off(&r.radiance, 1.0, -5.0..3.0);
    assert!(worst < 0.15, "the bracket: {worst} stops off");
    assert!(r.ghost.data.iter().all(|g| *g < 0.01), "nothing moved");
    // the file says how the camera shows that light, so it opens looking as the shots do
    let bytes = write_linear_dng(&r.radiance, &r.color, r.orientation, &r.metadata, r.baseline_exposure, DngSamples::Half, &[]).unwrap();
    let curve = lightcraft_raw::decode(&bytes).unwrap().color.profile.tone_curve.expect("a tone curve");
    let usual = lightcraft_color::camera_curve::knots();
    assert!(curve.points.iter().zip([[0.0, 0.0]].iter().chain(usual)).all(|(a, b)| (a[0] - b[0]).abs() < 1e-3 && (a[1] - b[1]).abs() < 3e-3));
    assert_eq!((curve.points.len(), curve.points.last()), (33, Some(&[1.0, 1.0])));
}

/// A file read at a smaller size overshoots white at hard edges; it is the camera's picture all the same.
#[test]
fn a_smaller_picture_keeps_the_cameras_curve() {
    let (w, h) = (2400u32, 1600u32);
    let rgb: Vec<u8> = (0..w * h).flat_map(|i| [if (i % w / 40 + i / w / 40) % 2 == 0 { 255u8 } else { 0 }; 3]).collect();
    for edge in [None, Some(1500), Some(900)] {
        let f = load_frame(&he_nef_of(w, h, &rgb, 50), edge, false, false).unwrap();
        assert!(f.camera_curve && f.display_referred, "{edge:?}");
    }
}
