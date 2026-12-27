//! A decoder the app brings along (`set_add_on`): asked first, its answer decoded by the usual code. A file of its
//! own, since there is only one per process.

use craft_tiff::{ByteOrder, IfdBuilder, ImageData, TiffWriter, Value, tags as t};
use std::sync::atomic::{AtomicUsize, Ordering};

/// How often the samples were asked for.
static SAMPLES: AtomicUsize = AtomicUsize::new(0);

/// A 32 × 24 Sony CFA file with every sample at `level`.
fn arw(level: u16) -> Vec<u8> {
    let mut raw = IfdBuilder::new();
    raw.set(t::MAKE, Value::Ascii("SONY".into()));
    raw.set(t::MODEL, Value::Ascii("ILCE-7CR".into()));
    raw.set(t::IMAGE_WIDTH, Value::Long(vec![32]));
    raw.set(t::IMAGE_LENGTH, Value::Long(vec![24]));
    raw.set(t::BITS_PER_SAMPLE, Value::Short(vec![16]));
    raw.set(t::SAMPLES_PER_PIXEL, Value::Short(vec![1]));
    raw.set(t::PHOTOMETRIC, Value::Short(vec![t::photometric::CFA]));
    raw.set(t::COMPRESSION, Value::Short(vec![1]));
    raw.set(t::WHITE_LEVEL, Value::Long(vec![16383]));
    raw.set(0x7310, Value::Short(vec![512; 4]));
    raw.set(0x7313, Value::Short(vec![2048, 1024, 1024, 1536]));
    raw.set_image(ImageData::Strips { rows_per_strip: 24, strips: vec![level.to_le_bytes().repeat(32 * 24)] });
    TiffWriter::new(ByteOrder::Little, false).write(&[raw]).unwrap()
}

/// The add-on of this test: raw files with "boxed" and another file after them are its own, and that file is its
/// answer; ones that end with "broken" it can't read.
fn unbox(bytes: &[u8], samples: bool) -> Option<Result<Vec<u8>, String>> {
    if samples {
        SAMPLES.fetch_add(1, Ordering::Relaxed);
    }
    if bytes.ends_with(b"broken") {
        return Some(Err("the box is broken".into()));
    }
    bytes.windows(5).position(|w| w == b"boxed").map(|at| Ok(bytes[at + 5..].to_vec()))
}

#[test]
fn an_add_on_is_asked_first_and_its_answer_is_decoded_here() {
    let plain = arw(9000);
    let outside = arw(1);
    let boxed = [outside.as_slice(), b"boxed", &plain].concat();
    let samples = |bytes: &[u8]| lightcraft_raw::decode(bytes).map(|i| format!("{:?}", i.data)).unwrap();
    assert_eq!(lightcraft_raw::add_on(), None);
    assert_eq!(samples(&boxed), samples(&outside));
    assert!(lightcraft_raw::set_add_on("box-1", unbox));
    assert!(!lightcraft_raw::set_add_on("box-2", unbox), "only one");
    assert_eq!(lightcraft_raw::add_on(), Some("box-1"));
    let (theirs, ours) = (lightcraft_raw::decode(&boxed).unwrap(), lightcraft_raw::decode(&plain).unwrap());
    assert_eq!(format!("{:?}", theirs.data), format!("{:?}", ours.data));
    assert_eq!((theirs.width, theirs.height, theirs.metadata.model.as_deref()), (32, 24, Some("ILCE-7CR")));
    assert_eq!(theirs.info(), ours.info(), "white balance, levels, colour: read as ever");
    assert_eq!(SAMPLES.load(Ordering::Relaxed), 2);
    // the headers alone don't make it decode the samples
    assert_eq!(lightcraft_raw::probe_info(&boxed).unwrap(), ours.info());
    assert_eq!(SAMPLES.load(Ordering::Relaxed), 2);
    assert_eq!(samples(&outside), samples(&arw(1)), "files that aren't its own: as ever");
    assert!(lightcraft_raw::decode(b"boxed, but no raw").is_err());
    let why = lightcraft_raw::decode(&[outside.as_slice(), b"broken"].concat()).unwrap_err().to_string();
    assert!(why.contains("the box is broken"), "{why}");
}
