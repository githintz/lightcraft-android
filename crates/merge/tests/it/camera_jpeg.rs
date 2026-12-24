//! A raw nobody can decode (Nikon's High Efficiency NEF) is merged from the camera's JPEG in it.

use lightcraft_codecs::encode::{ChromaSubsampling, EncodeImage, EncodeMeta, Samples, encode_jpeg};
use lightcraft_geom::Orientation;
use lightcraft_merge::frame::{load_camera_picture, load_frame};
use lightcraft_tiff::{ByteOrder, IfdBuilder, ImageData, TiffWriter, Value};

/// A NEF as the Z 8 writes it in High Efficiency: a JPEG XS strip, and a `w` × `h` JPEG of the photo beside it;
/// 1/50 s, f/8, ISO 200, turned 90° clockwise.
fn he_nef(w: u32, h: u32) -> Vec<u8> {
    let rgb: Vec<u8> = (0..w * h).flat_map(|i| [(i % w * 255 / w) as u8, 128, 64]).collect();
    let jpeg = encode_jpeg(&EncodeImage::new(w, h, 3, Samples::U8(&rgb)), 90, ChromaSubsampling::default(), &EncodeMeta::default()).unwrap();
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
    exif.set(33434, Value::Rational(vec![(1, 50)]));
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
    let full = load_frame(&bytes, None, false).unwrap();
    assert_eq!((full.width(), full.height(), full.raw, full.orientation), (2400, 1600, false, Orientation::from_exif(6)));
    let ev = (200.0f64 / 50.0 / 64.0).log2();
    assert!((full.exposure.unwrap() - ev).abs() < 1e-6, "the raw's own exposure: {:?}", full.exposure);
    let small = load_frame(&bytes, Some(1024), true).unwrap();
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
    let err = load_frame(&he_nef(640, 424), None, false).unwrap_err().to_string();
    assert!(err.contains("High Efficiency"), "{err}");
}
