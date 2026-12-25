//! The white a camera balanced a photo for, read from a raw file's tags or from the Exif data of a picture the
//! camera made: a NEF's maker note says it, also in the variants that aren't decoded (High Efficiency).

use craft_tiff::{Tiff, makernote, tags as t};

use crate::{ColorData, Metadata, RawFormat, probe, probe_info};

/// Nikon maker note: the as-shot red and blue multipliers.
const WB_RB_LEVELS: u16 = 0x000c;
/// Nikon maker note: the colour temperature the camera states for the white balance it shot with, whatever the setting
/// (tag name from the ExifTool Nikon tag documentation; see [`crate::kelvin_builtin`]).
const COLOR_TEMPERATURE_AUTO: u16 = 0x004f;

/// What a raw file's as-shot white is worked out from ([`white_facts`]).
#[derive(Clone, Debug)]
pub struct WhiteFacts {
    pub format: RawFormat,
    pub color: ColorData,
    pub wb_multipliers: Option<[f32; 3]>,
    /// The colour temperature (K) the camera says it balanced the photo for (Nikon's maker note).
    pub stated_kelvin: Option<f64>,
    pub metadata: Metadata,
}

/// The colour tags, white balance multipliers and camera of a raw file. For a NEF they are read from its tags and
/// maker note alone, so the front of the file is enough and variants that aren't decoded (High Efficiency) have
/// them too; other formats go through [`probe_info`].
pub fn white_facts(bytes: &[u8]) -> Option<WhiteFacts> {
    match probe(bytes)? {
        RawFormat::Nef | RawFormat::Nrw => nikon(bytes),
        format => {
            let i = probe_info(bytes).ok()?;
            Some(WhiteFacts { format, color: i.color, wb_multipliers: i.wb_multipliers, stated_kelvin: None, metadata: i.metadata })
        }
    }
}

/// The colour temperature (K) the camera says it balanced this photo for, read from a raw file or from the Exif data of
/// a picture the camera made (Nikon's maker note). `None` when the file doesn't say.
pub fn stated_kelvin(bytes: &[u8]) -> Option<f64> {
    if bytes.starts_with(&[0xff, 0xd8]) {
        return nikon(&lightcraft_meta::embedded(bytes).exif?)?.stated_kelvin;
    }
    white_facts(bytes)?.stated_kelvin
}

/// [`white_facts`] of a NEF or NRW, or of the Exif block (a TIFF) of a Nikon JPEG.
fn nikon(bytes: &[u8]) -> Option<WhiteFacts> {
    let tiff = Tiff::parse(bytes).ok()?;
    let ifd0 = tiff.ifds.first()?;
    let make = ifd0.string(t::MAKE).unwrap_or_default();
    let model = ifd0.string(t::MODEL).unwrap_or_default();
    let mn = tiff.exif().and_then(|e| e.get(t::MAKER_NOTE)).and_then(|e| makernote::parse_makernote(bytes, e.offset, e.count() as u64, tiff.order, &make));
    let mn = mn.as_ref();
    Some(WhiteFacts {
        format: RawFormat::Nef,
        color: ColorData { kelvin_presets: crate::kelvin_builtin::find(Some(&make), &model), ..Default::default() },
        wb_multipliers: mn
            .and_then(|m| m.ifd.f64s(WB_RB_LEVELS))
            .filter(|v| v.len() >= 2 && v[0] > 0.1 && v[1] > 0.1 && v[0] < 10.0 && v[1] < 10.0)
            .map(|v| [v[0] as f32, 1.0, v[1] as f32]),
        stated_kelvin: mn.and_then(|m| m.ifd.u16(COLOR_TEMPERATURE_AUTO)).map(f64::from).filter(|k| (2000.0..=15000.0).contains(k)),
        metadata: lightcraft_meta::from_tiff(&tiff),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use craft_tiff::{ByteOrder, IfdBuilder, ImageData, TiffWriter, Value};

    /// A High Efficiency NEF (compression 34713 without a table: not decoded), with its picture cut off and, when
    /// `kelvin` is given, a maker note that states it.
    fn nef(kelvin: Option<u16>) -> Vec<u8> {
        let mut raw = IfdBuilder::new();
        raw.set(t::NEW_SUBFILE_TYPE, Value::Long(vec![0]));
        raw.set(t::IMAGE_WIDTH, Value::Long(vec![8]));
        raw.set(t::IMAGE_LENGTH, Value::Long(vec![8]));
        raw.set(t::BITS_PER_SAMPLE, Value::Short(vec![14]));
        raw.set(t::COMPRESSION, Value::Short(vec![34713]));
        raw.set(t::PHOTOMETRIC, Value::Short(vec![t::photometric::CFA]));
        raw.set(t::CFA_REPEAT_PATTERN_DIM, Value::Short(vec![2, 2]));
        raw.set(t::CFA_PATTERN_EP, Value::Byte(vec![2, 1, 1, 0]));
        raw.set_image(ImageData::Strips { rows_per_strip: 8, strips: vec![vec![0; 64]] });
        let mut ifd0 = IfdBuilder::new();
        ifd0.set(t::MAKE, Value::Ascii("NIKON CORPORATION".into()));
        ifd0.set(t::MODEL, Value::Ascii("NIKON TEST".into()));
        if let Some(k) = kelvin {
            let mut mn = IfdBuilder::new();
            mn.set(COLOR_TEMPERATURE_AUTO, Value::Short(vec![k]));
            let mut note = b"Nikon\0\x02\x10\0\0".to_vec();
            note.extend(TiffWriter::new(ByteOrder::Big, false).write(&[mn]).unwrap());
            let mut exif = IfdBuilder::new();
            exif.set(t::MAKER_NOTE, Value::Undefined(note));
            ifd0.set_child(t::EXIF_IFD, exif);
        }
        ifd0.add_sub_ifd(raw);
        TiffWriter::new(ByteOrder::Big, false).write(&[ifd0]).unwrap()
    }

    #[test]
    fn the_cameras_white_is_read_from_the_tags_alone() {
        let bytes = nef(Some(5040));
        assert!(crate::decode(&bytes).is_err());
        let white = |b: &[u8]| white_facts(b).map(|w| (w.stated_kelvin, w.wb_multipliers));
        assert_eq!(white(&bytes), Some((Some(5040.0), None)));
        // nothing stated, or not a temperature
        assert_eq!(white(&nef(Some(0))), Some((None, None)));
        assert_eq!(white(&nef(None)), Some((None, None)));
        assert_eq!(white(b"not a raw"), None);
        // and from the Exif data of a JPEG the camera made
        let exif = nef(Some(5470));
        let mut jpeg = vec![0xff, 0xd8, 0xff, 0xe1];
        jpeg.extend(((exif.len() + 8) as u16).to_be_bytes());
        jpeg.extend(b"Exif\0\0");
        jpeg.extend(&exif);
        jpeg.extend([0xff, 0xd9]);
        assert_eq!((stated_kelvin(&jpeg), stated_kelvin(&bytes)), (Some(5470.0), Some(5040.0)));
        assert_eq!((stated_kelvin(&[0xff, 0xd8, 0xff, 0xd9]), stated_kelvin(b"nothing")), (None, None));
    }
}
