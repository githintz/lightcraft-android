use super::*;
use crate::removal::{removal_file_ok, removal_files};

fn temp_dir(tag: &str) -> std::path::PathBuf {
    let d = std::env::temp_dir().join(format!("lc-mobile-{tag}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&d);
    std::fs::create_dir_all(&d).unwrap();
    d
}

fn first_photo(s: &MobileSession) -> u64 {
    let photos = s.photos();
    assert!(!photos.is_empty(), "the demo library has photos");
    photos[0].id
}

fn control(s: &MobileSession, id: &str) -> DevelopControl {
    s.develop_controls().into_iter().find(|c| c.id == id).unwrap()
}

#[test]
fn demo_lists_photos_controls_and_commands() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    assert_eq!(s.active_photo(), Some(id));
    let commands = s.commands();
    assert!(commands.iter().any(|c| c.id == "develop.set" && c.enabled));
    assert!(commands.iter().any(|c| c.id == "edit.undo" && !c.enabled && c.disabled_reason.is_some()));
    let exposure = control(&s, "light.exposure");
    assert_eq!((exposure.section.as_str(), exposure.section_label.as_str()), ("light", "Light"));
    assert_eq!((exposure.min, exposure.max, exposure.default_value), (-5.0, 5.0, 0.0));
    assert_eq!(exposure.track, SliderTrack::Centered);
    // demo photos are rendered images: relative white balance, like the desktop's
    assert!(s.develop_controls().iter().all(|c| c.id != "wb.temp"));
    let temp = control(&s, RELATIVE_TEMP);
    assert_eq!((temp.min, temp.max, temp.value, temp.track), (-100.0, 100.0, 0.0, SliderTrack::Temp));
    s.set_control(RELATIVE_TEMP.into(), 40.0).unwrap();
    assert!((control(&s, RELATIVE_TEMP).value - 40.0).abs() < 1e-6);
    assert!(s.execute("develop.get".into(), String::new()).unwrap().contains("\"temp\""));
    s.reset_control(RELATIVE_TEMP.into()).unwrap();
    assert!(control(&s, RELATIVE_TEMP).value.abs() < 1e-6);
    let tint = control(&s, "wb.tint");
    assert_eq!((tint.min, tint.max), (-100.0, 100.0));
}

/// The editor's Undo reaches back only to where the photo was opened: a library step before it (an
/// album here) stays out of its reach, and comes back once the editor is left.
#[test]
fn the_editors_undo_stops_where_the_photo_was_opened() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.execute("album.create".into(), r#"{"name": "Before"}"#.into()).unwrap();
    assert!(s.history().undo.is_some(), "the library step is undoable from the library");
    s.open_photo(id).unwrap();
    assert_eq!(s.history().undo, None, "nothing of this photo's to undo yet");
    assert_eq!(s.undo().unwrap().undo, None, "undo does nothing");
    assert!(s.library_overview().albums.iter().any(|a| a.name == "Before"), "the album stays");
    s.set_control("light.exposure".into(), 0.5).unwrap();
    assert!(s.history().undo.is_some());
    let after = s.undo().unwrap();
    assert_eq!((after.undo, after.redo.is_some()), (None, true), "the edit is undone, and no further");
    assert!(s.library_overview().albums.iter().any(|a| a.name == "Before"));
    s.close_editor();
    assert!(s.history().undo.is_some(), "out of the editor the library step is undoable again");
}

/// A tool's Cancel takes back every step since it opened, for good: Redo doesn't offer them, and
/// the steps before the tool stay, however many steps (or none) it made.
#[test]
fn discarded_steps_are_not_redoable() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    s.set_control("light.exposure".into(), 0.5).unwrap();
    let mark = s.history_depth();
    assert_eq!(s.discard_to(mark).unwrap().undo.as_deref(), Some("Exposure"), "nothing done: nothing taken back");
    s.execute("crop.set".into(), r#"{"rect": [0.0, 0.25, 1.0, 0.5]}"#.into()).unwrap();
    s.execute("crop.straighten".into(), r#"{"angle": 10}"#.into()).unwrap();
    let h = s.discard_to(mark).unwrap();
    assert_eq!((h.undo.is_some(), h.redo), (true, None), "the exposure stays; nothing to redo");
    assert_eq!(control(&s, "light.exposure").value, 0.5);
    assert_eq!(s.history_depth(), mark);
    assert_eq!(s.discard_to(0).unwrap().undo, None, "no further back than the photo's opening");
    assert_eq!(control(&s, "light.exposure").value, 0.0);
}

/// The export sheet's sizes follow the crop: full size is the cropped size, and a long edge stays
/// what it says.
#[test]
fn export_sizes_follow_the_crop() {
    let s = MobileSession::demo();
    let p = s.photos().into_iter().find(|p| p.width > p.height).unwrap();
    s.open_photo(p.id).unwrap();
    assert_eq!(s.export_size(p.id, String::new()).unwrap(), ImageSize { width: p.width, height: p.height });
    s.execute("crop.aspect".into(), r#"{"aspect": "1x1"}"#.into()).unwrap();
    assert_eq!(s.export_size(p.id, String::new()).unwrap(), ImageSize { width: p.height, height: p.height });
    let small = s.export_size(p.id, r#"{"longEdge": 2048}"#.into()).unwrap();
    assert_eq!((small.width, small.height), (2048, 2048));
}

/// Cancel with a finger still down: the open adjustment is taken back too, and nothing before.
#[test]
fn discarding_ends_an_open_adjustment_first() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    s.set_control("light.exposure".into(), 0.5).unwrap();
    let mark = s.history_depth();
    s.begin_adjustment("Contrast".into()).unwrap();
    s.set_control("light.contrast".into(), 30.0).unwrap();
    let h = s.discard_to(mark).unwrap();
    assert_eq!((h.undo.as_deref(), h.redo), (Some("Exposure"), None));
    assert_eq!((control(&s, "light.contrast").value, control(&s, "light.exposure").value), (0.0, 0.5));
}

/// An untouched gallery copy discarded while the next photo is already in the editor: that photo
/// stays the one being edited, and Undo doesn't offer the discard.
#[test]
fn discarding_a_photo_keeps_the_editor_and_its_history() {
    let s = MobileSession::demo();
    let photos = s.photos();
    let (a, b) = (photos[0].id, photos[1].id);
    s.open_photo(b).unwrap();
    s.discard_photo(a).unwrap();
    assert!(s.photos().iter().all(|p| p.id != a), "a is gone");
    assert_eq!(s.active_photo(), Some(b));
    assert_eq!(s.history().undo, None, "nothing of b's to undo, and not the discard");
    s.set_control("light.exposure".into(), 0.5).unwrap();
    assert_eq!(s.history().undo.as_deref(), Some("Exposure"));
    assert_eq!(s.undo().unwrap().undo, None);
}

/// A message's Undo takes back the step it reported, and nothing else: not once a later step came.
#[test]
fn undo_at_takes_back_only_its_own_step() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.execute("album.create".into(), r#"{"name": "First"}"#.into()).unwrap();
    let first = s.history_depth();
    s.execute("album.create".into(), r#"{"name": "Second"}"#.into()).unwrap();
    assert!(!s.undo_at(first).unwrap(), "a later step came: nothing is undone");
    let names = |s: &MobileSession| s.library_overview().albums.iter().map(|a| a.name.clone()).collect::<Vec<_>>();
    assert!(names(&s).contains(&"First".to_string()) && names(&s).contains(&"Second".to_string()));
    let second = s.history_depth();
    assert!(s.undo_at(second).unwrap());
    assert!(!names(&s).contains(&"Second".to_string()) && names(&s).contains(&"First".to_string()));
    assert!(s.undo_at(first).unwrap(), "now the first is the newest again");
    // in the editor, no further back than the photo's opening
    s.execute("album.create".into(), r#"{"name": "Third"}"#.into()).unwrap();
    let third = s.history_depth();
    s.open_photo(id).unwrap();
    assert!(!s.undo_at(third).unwrap());
}

#[test]
fn a_slider_drag_is_one_undo_step() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    let before = control(&s, "light.exposure").value;
    let hash = s.photo(id).unwrap().settings_hash;
    s.begin_adjustment("Exposure".into()).unwrap();
    for v in [0.25, 0.5, 1.25] {
        s.set_control("light.exposure".into(), v).unwrap();
    }
    s.end_adjustment().unwrap();
    assert_eq!(control(&s, "light.exposure").value, 1.25);
    assert_ne!(s.photo(id).unwrap().settings_hash, hash, "thumbnail caches see the edit");
    assert_eq!(s.history(), EditHistory { undo: Some("Exposure".into()), redo: None });
    let h = s.undo().unwrap();
    assert_eq!(control(&s, "light.exposure").value, before);
    assert_eq!(h.redo.as_deref(), Some("Exposure"));
    s.redo().unwrap();
    assert_eq!(control(&s, "light.exposure").value, 1.25);
    s.reset_control("light.exposure".into()).unwrap();
    assert_eq!(control(&s, "light.exposure").value, 0.0);
}

/// Given a guide drawn on the crop view, when it's added through the view's mapping, then the
/// photo is straightened along it (the view shows it upright) and the view's points map back to
/// the guide the photo keeps; a point off any photo maps to nothing.
#[test]
fn guided_upright_guides_stay_where_they_were_drawn() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    assert!(s.upright_guides(id).is_empty());
    let a = s.guide_point(id, 0.2, 0.1);
    let b = s.guide_point(id, 0.25, 0.9);
    s.execute("geometry.guides".into(), json!({"guides": [[a[0], a[1], b[0], b[1]]], "add": true}).to_string()).unwrap();
    let g = s.upright_guides(id);
    assert_eq!(g.len(), 4);
    assert!((g[0] - g[2]).abs() < 1e-3, "one guide makes its line upright: {g:?}");
    let back = [s.guide_point(id, g[0], g[1]), s.guide_point(id, g[2], g[3])];
    for (got, want) in back.iter().flatten().zip([a[0], a[1], b[0], b[1]]) {
        assert!((got - want).abs() < 1e-6, "{back:?}");
    }
    // a second guide: the correction now warps the view, and both guides still map back to where they were drawn
    let c = s.guide_point(id, 0.8, 0.1);
    let d = s.guide_point(id, 0.75, 0.9);
    s.execute("geometry.guides".into(), json!({"guides": [[c[0], c[1], d[0], d[1]]], "add": true}).to_string()).unwrap();
    let g = s.upright_guides(id);
    assert_eq!(g.len(), 8);
    assert!(s.guide_point(u64::MAX, 0.5, 0.5).is_empty());
    assert!(s.guide_point(id, f64::NAN, 0.5).is_empty());
}

#[test]
fn renders_fit_the_requested_size() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    for (draft, before) in [(false, false), (true, false), (false, true)] {
        let img = s.render_view(id, 96, 64, draft, before, None).unwrap();
        assert!(img.width <= 96 && img.height <= 64 && (img.width == 96 || img.height == 64), "{}x{}", img.width, img.height);
        assert_eq!(img.rgba.len(), img.width as usize * img.height as usize * 4);
        assert!(img.rgba.as_chunks::<4>().0.iter().all(|px| px[3] == 255), "opaque");
        assert_eq!(img.histogram.luma.len(), 256);
        assert_eq!(img.draft, draft);
    }
    let thumb = s.render_thumbnail(id, 100).unwrap();
    assert_eq!(thumb.width.max(thumb.height), 128, "rounded up to a cached size");
    s.release_view();
}

#[test]
fn quick_views_and_prefetch_prepare_the_editor() {
    let s = MobileSession::demo();
    let photos = s.photos();
    let (a, b) = (photos[0].id, photos[1].id);
    // nothing rendered yet: a thumbnail-size stand-in
    let quick = s.render_quick_view(a, 1000).unwrap();
    assert!(quick.width.max(quick.height) <= 512 && quick.draft, "{}x{}", quick.width, quick.height);
    // prefetched: the photo's own view render is there at once
    s.prefetch_view(b, 120, 80);
    let view = s.render_quick_view(b, 1000).unwrap();
    assert_eq!((view.width.max(view.height), view.photo), (120, b));
    assert!(s.render_quick_view(u64::MAX, 64).is_none());
    s.prefetch_view(u64::MAX, 64, 64);
    // the before view keeps its own stages: switching back and forth renders both
    s.open_photo(a).unwrap();
    for before in [false, true, false, true] {
        assert!(s.render_view(a, 64, 64, false, before, None).is_ok());
    }
}

#[test]
fn presets_profiles_and_the_panel_state() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    let presets = s.presets();
    assert!(presets.len() >= 20 && presets.iter().all(|p| p.builtin && !p.group.is_empty()), "{}", presets.len());
    let thumb = s.render_preset_thumbnail(id, presets[0].id.clone(), 96).unwrap();
    assert_eq!(thumb.width.max(thumb.height), 96);
    assert!(matches!(s.render_preset_thumbnail(id, "no-such-preset".into(), 96), Err(MobileError::Command(_))));
    s.apply_preset(presets[0].id.clone(), 50.0).unwrap();
    assert!(s.history().undo.is_some_and(|u| u.starts_with("Preset:")));
    let profiles = s.profiles();
    assert!(profiles.iter().any(|p| p.id == "lc.color") && profiles.iter().any(|p| p.id == "lc.mono"));
    assert!(s.render_profile_thumbnail(id, "lc.mono".into(), 64).is_ok());
    assert!(s.render_profile_thumbnail(id, "no.such.profile".into(), 64).is_err());
    let modes = white_balance_modes();
    assert_eq!(modes[0], Choice { id: "asShot".into(), label: "As Shot".into() });
    assert_eq!(modes.last().map(|m| m.id.as_str()), Some("custom"));
    s.execute("develop.wb".into(), r#"{"mode": "daylight"}"#.into()).unwrap();
    s.execute("develop.treatment".into(), r#"{"bw": true}"#.into()).unwrap();
    let st = s.develop_state().unwrap();
    assert_eq!((st.wb_mode.as_str(), st.black_and_white, st.vignette_style.as_str()), ("daylight", true, "highlightPriority"));
    s.execute("develop.profile".into(), r#"{"id": "lc.vivid"}"#.into()).unwrap();
    s.execute("develop.treatment".into(), r#"{"bw": false}"#.into()).unwrap();
    let st = s.develop_state().unwrap();
    assert_eq!((st.profile.as_str(), st.profile_name.as_str(), st.black_and_white), ("lc.vivid", "Vivid", false));
    assert!(s.open_photo(u64::MAX).is_err(), "an unknown photo is an error");
    s.execute("library.select".into(), r#"{"ids": []}"#.into()).unwrap();
    assert!(s.develop_state().is_none(), "nothing is being edited");
}

#[test]
fn the_title_menu_counts_views_and_albums() {
    let s = MobileSession::demo();
    let all = s.photos().len() as u32;
    let o = s.library_overview();
    assert_eq!(o.all, all);
    assert_eq!(o.edited + o.unedited, all, "every photo is edited or not");
    assert_eq!(o.deleted, 0);
    // the filter's places (the demo's are location lines), with the counts the filter agrees with
    let place = o.places.first().expect("the demo photos have places");
    let shown = s.execute("library.filter".into(), format!(r#"{{"place": "{}"}}"#, place.name.to_uppercase())).unwrap();
    assert!(shown.contains(&format!("\"count\":{}", place.count)), "{shown} for {place:?}");
    s.execute("library.clearFilter".into(), "{}".into()).unwrap();
    // a crop to a quarter of the height makes the photo four times as wide for its height;
    // deleting one moves it to Recently Deleted
    let id = first_photo(&s);
    let before = s.photo(id).unwrap().aspect;
    s.open_photo(id).unwrap();
    s.execute("crop.set".into(), r#"{"rect": [0.0, 0.25, 1.0, 0.5]}"#.into()).unwrap();
    let edited = s.photo(id).unwrap();
    assert!(edited.edited && edited.modified.is_some(), "{edited:?}");
    assert!((edited.aspect / before - 4.0).abs() < 0.05, "{before} → {}", edited.aspect);
    s.execute("album.create".into(), r#"{"name": "Trip", "addSelected": true}"#.into()).unwrap();
    s.execute("photo.delete".into(), format!(r#"{{"ids": [{}]}}"#, s.photos()[1].id)).unwrap();
    let o = s.library_overview();
    assert_eq!((o.all, o.deleted, o.edited + o.unedited), (all - 1, 1, all - 1));
    let trip = o.albums.iter().find(|a| a.name == "Trip").unwrap();
    assert_eq!((trip.count, trip.cover, trip.smart), (1, Some(id), false));
    assert!(s.photos().iter().all(|p| p.aspect > 0.0 && !p.imported.is_empty()));
}

#[test]
fn export_encodes_a_file_without_writing_it() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    let jpeg = s.export(id, r#"{"format": "jpeg", "quality": 80, "longEdge": 64}"#.into()).unwrap();
    assert_eq!(jpeg.mime_type, "image/jpeg");
    assert!(jpeg.file_name.to_ascii_lowercase().ends_with(".jpg"), "{}", jpeg.file_name);
    assert_eq!(&jpeg.bytes[..2], &[0xFF, 0xD8]);
    assert_eq!(jpeg.width.max(jpeg.height), 64);
    let png = s.export(id, r#"{"format": "png", "longEdge": 32}"#.into()).unwrap();
    assert_eq!((png.mime_type.as_str(), &png.bytes[1..4]), ("image/png", &b"PNG"[..]));
}

#[test]
fn bad_input_is_an_error_not_a_crash() {
    let s = MobileSession::demo();
    assert!(matches!(s.execute("no.such.command".into(), "{}".into()), Err(MobileError::Command(_))));
    assert!(matches!(s.execute("photo.rate".into(), "{not json".into()), Err(MobileError::Command(_))));
    assert!(s.open_photo(u64::MAX).is_err(), "an unknown photo is an error, not a crash");
    s.execute("library.select".into(), r#"{"ids": []}"#.into()).unwrap();
    assert!(s.active_photo().is_none(), "nothing selected");
    assert!(s.set_control("light.exposure".into(), 1.0).is_err(), "no photo is being edited");
    s.open_photo(first_photo(&s)).unwrap();
    assert!(s.set_control("no.such.control".into(), 1.0).is_err());
    for v in [f64::NAN, f64::INFINITY] {
        assert!(matches!(s.set_control("light.exposure".into(), v), Err(MobileError::Command(m)) if m.contains("not a value")));
    }
    s.set_control("light.exposure".into(), 99.0).unwrap();
    assert_eq!(control(&s, "light.exposure").value, 5.0, "clamped to the range");
    assert!(matches!(s.render_view(u64::MAX, 64, 64, false, false, None), Err(MobileError::NoPhoto(_))));
    assert!(matches!(s.render_thumbnail(u64::MAX, 64), Err(MobileError::NoPhoto(_))));
    assert!(s.render_view(first_photo(&s), 0, 0, false, false, None).is_ok(), "a zero size renders one pixel");
    assert!(s.export(u64::MAX, String::new()).is_err());
    assert!(s.export(first_photo(&s), "[".into()).is_err());
    assert!(matches!(MobileSession::demo().redo(), Err(MobileError::Command(_))), "nothing to redo");
    for dir in ["", "relative/library"] {
        assert!(matches!(MobileSession::open(dir.into(), false), Err(MobileError::Library(_))), "{dir:?}");
    }
}

#[test]
fn a_library_on_disk_keeps_edits_and_imports() {
    let dir = temp_dir("library");
    let lib = dir.join("library").to_string_lossy().to_string();
    let id = {
        let s = MobileSession::open(lib.clone(), true).unwrap();
        let id = first_photo(&s);
        s.open_photo(id).unwrap();
        s.set_control("light.exposure".into(), 0.75).unwrap();
        // a file to import: one of the demo photos as a JPEG
        let jpeg = s.export(id, r#"{"format": "jpeg", "longEdge": 48}"#.into()).unwrap();
        let file = dir.join("incoming.jpg");
        std::fs::write(&file, &jpeg.bytes).unwrap();
        let report = s.import(vec![file.to_string_lossy().to_string()], true, false).unwrap();
        assert_eq!(report.imported.len(), 1, "{report:?}");
        assert!(!file.exists(), "moved into the library");
        let new = s.photo(report.imported[0]).unwrap();
        assert_eq!((new.format.as_str(), new.raw), ("JPEG", false));
        assert!(s.render_thumbnail(new.id, 128).is_ok());
        // the same photo again (another copy of it): a duplicate that names the photo it is
        let again = dir.join("again.jpg");
        std::fs::write(&again, &jpeg.bytes).unwrap();
        let report = s.import(vec![again.to_string_lossy().to_string()], true, false).unwrap();
        assert_eq!((report.imported.len(), report.duplicates), (0, 1), "{report:?}");
        assert_eq!(report.existing, vec![new.id]);
        // a gallery photo opened and left untouched goes again, its copy with it
        let copy = dir.join("copy.jpg");
        std::fs::write(&copy, &jpeg.bytes).unwrap();
        s.execute("photo.deletePermanently".into(), format!(r#"{{"ids": [{}]}}"#, new.id)).unwrap();
        let report = s.import(vec![copy.to_string_lossy().to_string()], true, false).unwrap();
        let back = report.imported[0];
        let path = match &s.lock().catalog.photo(PhotoId(back)).unwrap().source {
            catalog::Source::File { path } => std::path::PathBuf::from(path),
            other => panic!("{other:?}"),
        };
        assert!(path.starts_with(std::path::Path::new(&lib).join("Originals")) && path.exists(), "{path:?}");
        s.discard_photo(back).unwrap();
        assert!(!path.exists(), "its copy deleted");
        assert!(s.photo(back).is_none());
        assert!(s.photos().iter().all(|p| p.id != back));
        assert!(s.discard_photo(back).is_err(), "gone already");
        // Deleted's Delete takes the library's copy with it (it once stayed, and a re-import got a `-1` name)
        let third = dir.join("third.jpg");
        std::fs::write(&third, &jpeg.bytes).unwrap();
        let report = s.import(vec![third.to_string_lossy().to_string()], true, false).unwrap();
        let gone = report.imported[0];
        let kept = match &s.lock().catalog.photo(PhotoId(gone)).unwrap().source {
            catalog::Source::File { path } => std::path::PathBuf::from(path),
            other => panic!("{other:?}"),
        };
        assert!(kept.exists());
        s.execute("photo.delete".into(), format!(r#"{{"ids": [{gone}]}}"#)).unwrap();
        assert_eq!(s.delete_permanently(vec![gone]).unwrap(), 1);
        assert!(!kept.exists(), "its copy deleted");
        assert!(s.photo(gone).is_none());
        // the same file brought in again lands where the first copy was, under the same name
        let again = dir.join("third.jpg");
        std::fs::write(&again, &jpeg.bytes).unwrap();
        let report = s.import(vec![again.to_string_lossy().to_string()], true, false).unwrap();
        let back = match &s.lock().catalog.photo(PhotoId(report.imported[0])).unwrap().source {
            catalog::Source::File { path } => std::path::PathBuf::from(path),
            other => panic!("{other:?}"),
        };
        assert_eq!(back, kept, "the same name again, no `-1`");
        // a duplicate, asked to (the Gallery's Import duplicate): a photo of its own
        let dup = dir.join("dup.jpg");
        std::fs::write(&dup, &jpeg.bytes).unwrap();
        let report = s.import(vec![dup.to_string_lossy().to_string()], true, true).unwrap();
        assert_eq!((report.imported.len(), report.duplicates), (1, 0), "{report:?}");
        assert!(!dup.exists(), "moved into the library");
        id
    };
    let s = MobileSession::open(lib, true).unwrap();
    s.open_photo(id).unwrap();
    assert_eq!(control(&s, "light.exposure").value, 0.75, "saved as it was made");
    assert!(MobileSession::open(dir.join("library").to_string_lossy().to_string(), false).is_err(), "locked while open");
    drop(s);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn the_crop_tool_sees_the_crop_over_the_whole_photo() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    let f = s.crop_frame(id).unwrap();
    assert_eq!(f.rect, vec![0.0, 0.0, 1.0, 1.0]);
    assert_eq!((f.angle, f.aspect_w, f.aspect_h), (0.0, 0, 0));
    assert_eq!(f.corners, vec![0.0, 0.0, 1.0, 0.0, 1.0, 1.0, 0.0, 1.0]);
    // the right half: its corners are where the rectangle says (no straightening)
    s.execute("crop.set".into(), r#"{"rect": [0.5, 0.0, 1.0, 1.0]}"#.into()).unwrap();
    let f = s.crop_frame(id).unwrap();
    assert!((f.corners[0] - 0.5).abs() < 1e-9 && (f.corners[2] - 1.0).abs() < 1e-9, "{:?}", f.corners);
    // the crop view is the whole photo, the view only its right half
    let whole = s.render_crop_view(id, 200, 200, false).unwrap();
    let cropped = s.render_view(id, 200, 200, false, false, None).unwrap();
    let wide = |i: &RenderedImage| i.width as f64 / i.height as f64;
    assert!((wide(&whole) / wide(&cropped) - 2.0).abs() < 0.1, "{}×{} vs {}×{}", whole.width, whole.height, cropped.width, cropped.height);
    // straightened, the corners turn about the middle
    s.execute("crop.straighten".into(), r#"{"angle": 10}"#.into()).unwrap();
    let f = s.crop_frame(id).unwrap();
    assert!((f.angle - 10.0).abs() < 1e-9);
    assert!(f.corners.iter().any(|c| (c - c.round()).abs() > 1e-3), "{:?}", f.corners);
    assert!(s.crop_frame(u64::MAX).is_none());
}

#[test]
fn remove_spots_and_the_view_geometry() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    // uncropped, the view is the photo
    let g = s.view_geometry(id).unwrap();
    let at = |g: &ViewGeometry, u: f64, v: f64| {
        (g.to_photo[0] * u + g.to_photo[2] * v + g.to_photo[4], g.to_photo[1] * u + g.to_photo[3] * v + g.to_photo[5])
    };
    let (x, y) = at(&g, 0.5, 0.5);
    assert!((x - 0.5).abs() < 1e-6 && (y - 0.5).abs() < 1e-6, "{x} {y}");
    // cropped to the right half: the view's left edge is the photo's middle
    s.execute("crop.set".into(), r#"{"rect": [0.5, 0.0, 1.0, 1.0]}"#.into()).unwrap();
    let g = s.view_geometry(id).unwrap();
    let (x, _) = at(&g, 0.0, 0.5);
    assert!((x - 0.5).abs() < 1e-3, "{x}");
    assert!(s.spots(id).is_empty());
    s.execute("spot.add".into(), r#"{"mode": "heal", "points": [[0.7, 0.4], [0.72, 0.42]], "size": 0.03}"#.into()).unwrap();
    let spots = s.spots(id);
    assert_eq!(spots.len(), 1);
    assert_eq!((spots[0].mode.as_str(), spots[0].points.len(), spots[0].size), ("heal", 4, 0.03));
    assert_eq!(s.selected_spot(), Some(0));
    assert!(s.view_geometry(u64::MAX).is_none() && s.spots(u64::MAX).is_empty());
}

/// Plays the model: every hole drawn in one grey.
fn drawn(job: &std::sync::Arc<crate::removal::RemovalJob>) -> usize {
    let mut n = 0;
    while let Some(step) = job.next() {
        assert_eq!((step.rgb.len(), step.hole.len()), (512 * 512 * 12, 512 * 512 * 4));
        let grey: Vec<u8> = std::iter::repeat_n(0.5f32.to_le_bytes(), 512 * 512 * 3).flatten().collect();
        job.answer(grey).unwrap();
        n += 1;
    }
    n
}

#[test]
fn an_object_is_removed_tried_again_and_put_back() {
    let dir = temp_dir("removal");
    let s = MobileSession::open(dir.join("library").to_string_lossy().into_owned(), true).unwrap();
    let id = first_photo(&s);
    let before = s.history_depth();
    let (w, h) = (96u32, 64u32);
    let area: Vec<u8> = (0..w * h).map(|i| if (30..45).contains(&(i % w)) && (20..34).contains(&(i / w)) { 255 } else { 0 }).collect();
    let job = s.removal_begin(id, area, w, h, 0, None).unwrap();
    assert!(drawn(&job) >= 1);
    assert_eq!(s.removal_keep(id, &job, None).unwrap(), vec![0]);
    assert!(s.removal_keep(id, &job, None).is_err(), "a removal is kept once");
    assert_eq!(s.history_depth(), before + 1);
    let first = s.spots(id)[0].patch.clone().unwrap();
    let files = removal_files(s.edit_of(id).unwrap().develop);
    assert_eq!(files, vec![first.clone()]);
    let file = std::path::Path::new(&s.removals_dir().unwrap()).join(format!("{first}.lcpatch"));
    let bytes = std::fs::read(&file).unwrap();
    assert!(removal_file_ok(first.clone(), bytes.clone()));
    assert!(!removal_file_ok(first.clone(), bytes[..bytes.len() - 9].to_vec()));
    // another answer for the same place, then the first one again
    let kept = s.removal_result(id, 0).unwrap();
    let area = s.removal_area(id, 0, w, h).unwrap();
    assert!(area[(27 * w + 37) as usize] > 0 && area[0] == 0);
    let again = s.removal_begin(id, area, w, h, 1, Some(0)).unwrap();
    drawn(&again);
    assert_eq!(s.removal_keep(id, &again, Some(0)).unwrap(), vec![0]);
    assert_eq!(s.removal_attempt(id, 0), Some(1));
    assert_ne!(s.spots(id)[0].patch, Some(first.clone()));
    s.removal_use(id, 0, kept).unwrap();
    assert_eq!((s.spots(id).len(), s.spots(id)[0].patch.clone(), s.removal_attempt(id, 0)), (1, Some(first), Some(0)));
    assert!(s.removal_begin(id, vec![0; 6], w, h, 0, None).is_err());
    // put back
    s.execute("spot.delete".into(), r#"{"index": 0}"#.into()).unwrap();
    assert!(s.spots(id).is_empty());
    assert!(s.removal_coarse(id).is_empty() && !s.removal_refine(id).unwrap());
    std::fs::remove_dir_all(&dir).ok();
}

/// A thing found, on 96 × 64 places.
fn thing(b: [u32; 4], sky: bool) -> crate::removal::FoundThing {
    let (width, height) = (b[2] - b[0], b[3] - b[1]);
    crate::removal::FoundThing { x: b[0], y: b[1], width, height, on: vec![255; (width * height) as usize], stays: None, sky }
}

#[test]
fn what_was_found_is_removed_each_by_itself_and_as_one_step() {
    let dir = temp_dir("found");
    let s = MobileSession::open(dir.join("library").to_string_lossy().into_owned(), true).unwrap();
    let id = first_photo(&s);
    let (w, h) = (96u32, 64u32);
    let two = [thing([10, 30, 18, 44], false), thing([0, 6, 96, 9], true)];
    let mut chosen = vec![0u8; (w * h) as usize];
    for t in &two {
        (t.y..t.y + t.height).for_each(|y| (t.x..t.x + t.width).for_each(|x| chosen[(y * w + x) as usize] = 255));
    }
    let before = s.history_depth();
    // what isn't on the photo is left out
    let found = two.iter().cloned().chain([thing([90, 60, 99, 70], false)]).collect();
    let job = s.removal_begin_found(id, found, chosen.clone(), w, h).unwrap();
    let count = job.count();
    assert_eq!(count[1], 2);
    assert!(drawn(&job) >= 1);
    assert_eq!((job.count(), s.removal_keep(id, &job, None).unwrap()), (vec![2, 2], vec![0, 1]));
    assert_eq!((s.history_depth(), s.spots(id).len()), (before + 1, 2));
    assert_eq!((0..2).filter(|i| s.removal_by_model(id, *i)).count(), 1, "the sky's one needed no model");
    // each has its file, also the one in pieces
    for f in removal_files(s.edit_of(id).unwrap().develop) {
        let bytes = std::fs::read(std::path::Path::new(&s.removals_dir().unwrap()).join(format!("{f}.lcpatch"))).unwrap();
        assert!(removal_file_ok(f, bytes));
    }
    // only the line: no model is asked for
    let job = s.removal_begin_found(id, vec![two[1].clone()], (0..w * h).map(|i| if (6..9).contains(&(i / w)) { 255 } else { 0 }).collect(), w, h).unwrap();
    assert_eq!(drawn(&job), 0);
    // looking at nothing finds nothing, and a picture of another size is refused
    let rgba = vec![120u8; 96 * 64 * 4];
    assert!(s.find_people(id, rgba.clone(), 96, 64, Vec::new(), w, h).unwrap().is_empty());
    let sky: Vec<u8> = std::iter::repeat_n(4.0f32.to_le_bytes(), 32 * 32).flatten().collect();
    assert!(s.find_lines(id, rgba.clone(), 96, 64, sky.clone(), Vec::new(), 32, w, h).unwrap().is_empty());
    assert!(s.find_lines(id, rgba.clone(), 96, 64, sky.clone(), vec![1; 32 * 32], 32, w, h).unwrap().is_empty());
    assert!(s.find_lines(id, rgba.clone(), 95, 64, sky, Vec::new(), 32, w, h).is_err());
    assert!(s.find_people(u64::MAX, rgba, 96, 64, Vec::new(), w, h).is_err());
    std::fs::remove_dir_all(&dir).ok();
}

#[test]
fn masks_list_their_shape_and_adjustments() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    assert!(s.masks(id).is_empty() && s.selected_mask().is_none());
    s.execute("mask.add".into(), r#"{"kind": "radial", "center": [0.4, 0.5], "rx": 0.2, "ry": 0.1}"#.into()).unwrap();
    s.execute("mask.adjust".into(), r#"{"values": {"exposure": 1.0}}"#.into()).unwrap();
    let m = s.masks(id);
    assert_eq!(m.len(), 1);
    assert_eq!((m[0].kind.as_str(), m[0].parts, m[0].visible), ("radial", 1, true));
    let shape: Value = serde_json::from_str(&m[0].shape).unwrap();
    assert_eq!(shape["rx"], 0.2);
    let adjust: Value = serde_json::from_str(&m[0].adjust).unwrap();
    assert_eq!(adjust["exposure"], 1.0);
    assert_eq!(s.selected_mask(), Some(m[0].id));
    // a part taken away from it: listed with its own shape
    s.execute("mask.addComponent".into(), r#"{"op": "subtract", "kind": "radial", "center": [0.4, 0.5], "rx": 0.05, "ry": 0.05}"#.into()).unwrap();
    let parts = &s.masks(id)[0].components;
    assert_eq!(parts.len(), 2);
    assert_eq!((parts[0].op.as_str(), parts[1].op.as_str(), parts[1].kind.as_str()), ("add", "subtract", "radial"));
    let small: Value = serde_json::from_str(&parts[1].shape).unwrap();
    assert_eq!(small["rx"], 0.05);
    // the view with the mask shown over it differs from the view, as each mode, colour and opacity asks
    let overlay = |view: &str, color: u32, opacity: u8| Some(MaskOverlay { id: m[0].id, view: view.into(), color, opacity });
    let plain = s.render_view(id, 96, 96, false, false, None).unwrap();
    let red = s.render_view(id, 96, 96, false, false, overlay("color", 0xFF0000, 50)).unwrap();
    assert_ne!(plain.rgba, red.rgba);
    let blue = s.render_view(id, 96, 96, false, false, overlay("color", 0x0000FF, 50)).unwrap();
    assert_ne!(red.rgba, blue.rgba, "the colour asked");
    let faint = s.render_view(id, 96, 96, false, false, overlay("color", 0xFF0000, 10)).unwrap();
    assert_ne!(red.rgba, faint.rgba, "the opacity asked");
    // white on black: only greys, white in the mask's middle and black in the corner
    let wb = s.render_view(id, 96, 96, false, false, overlay("whiteOnBlack", 0, 50)).unwrap();
    assert!(wb.rgba.as_chunks::<4>().0.iter().all(|px| px[0] == px[1] && px[1] == px[2]));
    assert_eq!(&wb.rgba[..3], &[0, 0, 0]);
    // an unknown mode is the colour overlay; an opacity past 100 is 100
    let odd = s.render_view(id, 96, 96, false, false, overlay("sparkles", 0xFF0000, 50)).unwrap();
    assert_eq!(odd.rgba, red.rgba);
    let full = s.render_view(id, 96, 96, false, false, overlay("color", 0xFF0000, 100)).unwrap();
    assert_eq!(s.render_view(id, 96, 96, false, false, overlay("color", 0xFF0000, 255)).unwrap().rgba, full.rgba);
}

#[test]
fn the_curve_tool_sees_the_curves_as_the_engine_applies_them() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    let c = s.tone_curve(id).unwrap();
    assert!(c.master.is_empty() && c.red.is_empty());
    assert_eq!(c.parametric.len(), CURVE_SAMPLES);
    // a straight parametric curve: y = x
    assert!(c.parametric.iter().enumerate().all(|(i, y)| (y - i as f64 / (CURVE_SAMPLES - 1) as f64).abs() < 1e-3));
    assert_eq!(c.preset.as_deref(), Some("Linear"));
    assert!(c.presets.iter().any(|p| p == "Strong Contrast"));
    // a point curve, set as the Curve tool does
    s.execute("develop.curve".into(), r#"{"channel": "master", "points": [[0, 0], [0.5, 0.6], [1, 1]]}"#.into()).unwrap();
    let c = s.tone_curve(id).unwrap();
    assert_eq!(c.master, vec![0.0, 0.0, 0.5, 0.6, 1.0, 1.0]);
    assert_eq!(c.preset, None);
    // drawn through its points, never above 1
    let line = point_curve(c.master.clone(), 5);
    assert_eq!(line.len(), 5);
    assert!((line[2] - 0.6).abs() < 1e-9 && (line[4] - 1.0).abs() < 1e-9);
    assert!(line.windows(2).all(|w| w[1] >= w[0]));
    // shadows lifted: the parametric curve rises in the dark end
    s.set_control("curve.shadows".into(), 60.0).unwrap();
    let c = s.tone_curve(id).unwrap();
    assert!(c.parametric[16] > 16.0 / 128.0 + 0.01, "{}", c.parametric[16]);
    // too few points: a straight line; odd numbers ignore the last
    assert_eq!(point_curve(vec![0.3], 3), vec![0.0, 0.5, 1.0]);
}

/// A .cube imported (`profile.import`) is one of the profiles: listed in its group, its look
/// rendered for the browser, and still there when the library opens again.
#[test]
fn imported_luts_are_profiles_too() {
    let dir = temp_dir("luts");
    let lib = dir.join("library").to_string_lossy().to_string();
    let cube_path = dir.join("Warm.cube");
    let n = 5;
    let mut cube = String::from("LUT_3D_SIZE 5\n");
    for b in 0..n {
        for g in 0..n {
            for r in 0..n {
                let f = |v: usize| v as f32 / (n - 1) as f32;
                cube.push_str(&format!("{} {} {}\n", (f(r) * 1.1).min(1.0), f(g), f(b) * 0.9));
            }
        }
    }
    std::fs::write(&cube_path, &cube).unwrap();
    let id = {
        let s = MobileSession::open(lib.clone(), true).unwrap();
        let photo = first_photo(&s);
        let r = s.execute("profile.import".into(), serde_json::json!({"paths": [cube_path.to_string_lossy()]}).to_string()).unwrap();
        assert!(r.contains("\"imported\""), "{r}");
        let p = s.profiles().into_iter().find(|p| p.id.starts_with("lut:")).expect("the imported profile is listed");
        assert_eq!((p.name.as_str(), p.group.as_str()), ("Warm", "Imported"));
        assert!(s.render_profile_thumbnail(photo, p.id.clone(), 48).is_ok());
        p.id
    };
    let s = MobileSession::open(lib, false).unwrap();
    assert!(s.profiles().iter().any(|p| p.id == id), "the library keeps it");
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn versions_and_edits_carry_the_phones_time() {
    // the engine's default clock is a fixed test date; the phone's sessions use the real one
    let fixed = "2026-09-30T12:00:00";
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    s.execute("version.create".into(), r#"{"name": "Now"}"#.into()).unwrap();
    let v: serde_json::Value = serde_json::from_str(&s.execute("photo.inspect".into(), format!(r#"{{"id": {id}}}"#)).unwrap()).unwrap();
    let created = v["versions"].as_array().and_then(|a| a.last()).and_then(|x| x["created"].as_str()).unwrap_or_default().to_string();
    assert!(!created.is_empty() && created != fixed, "{created}");
    let lib = temp_dir("clock").to_string_lossy().into_owned();
    let s = MobileSession::open(lib, false).unwrap();
    assert_ne!((s.lock().clock)(), fixed);
}

#[test]
fn folders_come_with_their_albums() {
    let s = MobileSession::demo();
    let f: serde_json::Value =
        serde_json::from_str(&s.execute("album.create".into(), r#"{"name": "Trips", "folder": true}"#.into()).unwrap()).unwrap();
    let folder = f["id"].as_u64().unwrap();
    let a: serde_json::Value =
        serde_json::from_str(&s.execute("album.create".into(), format!(r#"{{"name": "Rome", "parent": {folder}}}"#)).unwrap()).unwrap();
    let album = a["id"].as_u64().unwrap();
    let o = s.library_overview();
    let trips = o.albums.iter().find(|x| x.id == folder).unwrap();
    assert!(trips.folder && trips.count == 1 && trips.parent.is_none());
    let rome = o.albums.iter().find(|x| x.id == album).unwrap();
    assert!(!rome.folder && rome.parent == Some(folder));
}

/// Two fingers on a slider show what it loses, a section held shows the photo without it, and
/// neither changes the photo or when it was last edited.
#[test]
fn a_held_finger_shows_lost_tones_and_a_section_left_out() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    let shot = |s: &MobileSession| s.render_view(id, 192, 128, false, false, None).unwrap();
    let as_shot = shot(&s);
    s.execute("develop.set".into(), r#"{"values": {"light.exposure": 3.5, "color.saturation": -100}}"#.into()).unwrap();
    let own = shot(&s);
    let settings = s.lock().develop_of(PhotoId(id)).unwrap();
    let edited = |s: &MobileSession| s.lock().catalog.photo(PhotoId(id)).unwrap().edited.clone();
    let when = edited(&s);
    assert!(when.is_some());
    let aided = |control: Option<&str>, without: &[&str]| {
        let aid = ViewAid { control: control.map(Into::into), without: without.iter().map(|x| (*x).into()).collect() };
        s.render_view_aided(id, 192, 128, false, aid).unwrap()
    };
    // lost highlights: only full or empty channels, black where nothing is lost
    let lost = aided(Some("light.exposure"), &[]);
    assert!(lost.rgba.as_chunks::<4>().0.iter().all(|p| p[..3].iter().all(|c| matches!(c, 0 | 255))));
    assert!(lost.rgba.as_chunks::<4>().0.iter().any(|p| p[..3] == [255; 3]) && lost.rgba != own.rgba);
    // a slider without such a view shows the photo
    assert_eq!(aided(Some("light.contrast"), &[]).rgba, own.rgba);
    // without Light it is only without colour, without both as it was shot
    let grey = aided(None, &["light", "curve"]);
    assert!(grey.rgba != own.rgba && grey.rgba.as_chunks::<4>().0.iter().all(|p| p[0].abs_diff(p[1]) <= 2 && p[1].abs_diff(p[2]) <= 2));
    assert_eq!(aided(None, &["light", "curve", "color", "mixer", "grading"]).rgba, as_shot.rgba);
    let part = s.render_view_window_without(id, 192, 128, 10, 10, 40, 30, vec!["light".into()]).unwrap().unwrap();
    assert_eq!((part.width, part.height), (40, 30));
    assert!(s.render_view_window_without(id, 192, 128, 10, 10, 40, 30, vec!["nothing".into()]).is_err());
    // the photo is as it was, and shows so
    assert_eq!(s.lock().develop_of(PhotoId(id)).unwrap(), settings);
    assert_eq!(edited(&s), when);
    assert_eq!(shot(&s).rgba, own.rgba);
}

/// A zoomed view renders only the window on screen: it is that part of the view rendered whole at
/// the frame's size, and costs the window's pixels whatever the zoom.
#[test]
fn a_view_window_is_that_part_of_the_whole_frame() {
    let s = MobileSession::demo();
    let id = first_photo(&s);
    s.open_photo(id).unwrap();
    let whole = s.render_view(id, 900, 900, false, false, None).unwrap();
    let (w, h) = (whole.width, whole.height);
    let (x, y, ww, wh) = (w / 3, h / 4, 160, 120);
    let win = s.render_view_window(id, w, h, x, y, ww, wh, false, None).unwrap().expect("no spots: never refused");
    assert_eq!((win.width, win.height), (ww, wh));
    let mut diff = 0u64;
    for j in 0..wh {
        for i in 0..ww {
            let a = (((y + j) * w + x + i) * 4) as usize;
            let b = ((j * ww + i) * 4) as usize;
            for c in 0..3 {
                diff += u64::from(whole.rgba[a + c].abs_diff(win.rgba[b + c]));
            }
        }
    }
    let mean = diff as f64 / f64::from(ww * wh * 3);
    assert!(mean < 3.0, "the window matches the whole render there (mean difference {mean:.2})");
    // zoomed far in, the window is still only what was asked for
    let deep = s.render_view_window(id, w * 6, h * 6, w * 3, h * 3, 1080, 1500, false, None).unwrap().unwrap();
    assert_eq!((deep.width, deep.height), (1080, 1500));
    // a window past the frame's edge is cut to the frame
    let edge = s.render_view_window(id, w, h, w - 50, h - 40, 400, 400, false, None).unwrap().unwrap();
    assert_eq!((edge.width, edge.height), (50, 40));
    assert!(matches!(s.render_view_window(u64::MAX, w, h, 0, 0, 10, 10, false, None), Err(MobileError::NoPhoto(_))));
}

/// A Shutterkeep photo joins the library before its original is on the phone: listed with what its
/// preview told, no undo step, kept on reopening, not renderable yet; once the file arrives the
/// engine reads it and renders it.
#[test]
fn a_cloud_photo_is_listed_first_and_read_when_its_original_arrives() {
    let dir = temp_dir("cloud");
    let lib = dir.join("library").to_string_lossy().to_string();
    let place = dir.join("library").join("Shutterkeep").join("drive.00000000000000aa").join("IMG_0042.JPG");
    let id = {
        let s = MobileSession::open(lib.clone(), true).unwrap();
        let undo_before = s.history().undo.clone();
        let ids = s
            .add_cloud_photos(vec![CloudPhoto {
                path: place.to_string_lossy().to_string(),
                file_name: "IMG_0042.JPG".into(),
                raw: false,
                width: 300,
                height: 200,
                captured: Some("2026-12-01T10:20:30".into()),
                file_size: 1234,
            }])
            .unwrap();
        assert_eq!(ids.len(), 1);
        let p = s.photo(ids[0]).unwrap();
        assert_eq!((p.file_name.as_str(), p.format.as_str(), p.raw, p.edited), ("IMG_0042.JPG", "JPG", false, false));
        assert!((p.aspect - 1.5).abs() < 1e-6, "{}", p.aspect);
        assert_eq!(p.captured.as_deref(), Some("2026-12-01T10:20:30"));
        assert_eq!(s.history().undo, undo_before, "not an undo step");
        assert!(s.render_thumbnail(ids[0], 128).is_err(), "nothing to render before the original arrives");
        ids[0]
    };
    let s = MobileSession::open(lib, false).unwrap();
    assert!(s.photo(id).is_some(), "kept in the library");
    // the original arrives: one of the demo photos as a JPEG, 48 px long
    let demo = s.photos().into_iter().find(|p| p.id != id).unwrap().id;
    let jpeg = s.export(demo, r#"{"format": "jpeg", "longEdge": 48}"#.into()).unwrap();
    std::fs::create_dir_all(place.parent().unwrap()).unwrap();
    std::fs::write(&place, &jpeg.bytes).unwrap();
    let undo_before = s.history().undo.clone();
    s.cloud_original_arrived(id).unwrap();
    let p = s.photo(id).unwrap();
    assert_eq!(p.width.max(p.height), 48, "its own size now: {}x{}", p.width, p.height);
    assert!(!p.edited);
    assert_eq!(s.history().undo, undo_before, "not an undo step");
    assert!(s.render_thumbnail(id, 128).is_ok());
    let _ = std::fs::remove_dir_all(&dir);
}

/// An import cut short leaves photos no record follows: they are listed with whether anything was
/// done to them, and leave the catalog without their (shared) file going.
#[test]
fn leftover_cloud_photos_are_listed_and_dropped_without_their_file() {
    let dir = temp_dir("cloud-leftovers");
    let lib = dir.join("library");
    let s = MobileSession::open(lib.to_string_lossy().to_string(), true).unwrap();
    let folder = lib.join("Shutterkeep");
    let place = folder.join("drive.00000000000000aa").join("IMG_0042.JPG");
    let photo = || CloudPhoto {
        path: place.to_string_lossy().to_string(),
        file_name: "IMG_0042.JPG".into(),
        raw: false,
        width: 300,
        height: 200,
        captured: None,
        file_size: 1234,
    };
    // the same photo three times: once followed, once left alone, once rated
    let ids = s.add_cloud_photos(vec![photo(), photo(), photo()]).unwrap();
    std::fs::create_dir_all(place.parent().unwrap()).unwrap();
    std::fs::write(&place, b"the original").unwrap();
    s.execute("photo.rate".into(), format!(r#"{{"ids":[{}],"rating":3}}"#, ids[2])).unwrap();
    let list = |followed: Vec<u64>| {
        let mut l = s.cloud_leftovers(folder.to_string_lossy().to_string(), followed);
        l.sort_by_key(|x| x.photo);
        l.into_iter().map(|x| (x.photo, x.worked, x.in_album)).collect::<Vec<_>>()
    };
    assert_eq!(list(vec![ids[0]]), [(ids[1], false, false), (ids[2], true, false)], "the demo photos aren't listed");
    assert!(!s.cloud_photo_worked(ids[0]) && s.cloud_photo_worked(ids[2]));
    let undo_before = s.history().undo.clone();
    s.drop_cloud_leftovers(vec![ids[1], 999_999]).unwrap();
    assert!(s.photo(ids[1]).is_none() && s.photo(ids[0]).is_some());
    assert_eq!(list(vec![ids[0]]), [(ids[2], true, false)]);
    assert!(place.is_file(), "the followed photo's original stays");
    assert_eq!(s.history().undo, undo_before, "not an undo step");
    let _ = std::fs::remove_dir_all(&dir);
}

/// A cloud photo opens before its original arrives: its preview becomes a smart preview the
/// engine renders and edits from; when the original arrives, the edit stays and the original is
/// rendered, with the preview's smart preview gone.
#[test]
fn a_cloud_photo_is_edited_from_its_preview_until_its_original_arrives() {
    let dir = temp_dir("cloud-preview");
    let lib = dir.join("library").to_string_lossy().to_string();
    let place = dir.join("library").join("Shutterkeep").join("drive.00000000000000bb").join("IMG_0043.JPG");
    let s = MobileSession::open(lib, true).unwrap();
    let demo = s.photos()[0].id;
    let preview = s.export(demo, r#"{"format": "jpeg", "longEdge": 64}"#.into()).unwrap();
    let id = s
        .add_cloud_photos(vec![CloudPhoto {
            path: place.to_string_lossy().to_string(),
            file_name: "IMG_0043.JPG".into(),
            raw: false,
            width: preview.width / 2,
            height: preview.height / 2,
            captured: None,
            file_size: 4321,
        }])
        .unwrap()[0];
    assert!(s.render_thumbnail(id, 64).is_err(), "nothing to render yet");
    assert!(!s.has_smart_preview(id), "no preview yet");
    s.cloud_preview(id, preview.bytes.clone(), 1, None).unwrap();
    assert!(s.has_smart_preview(id), "its preview is there to render from");
    let proxy = {
        let g = s.lock();
        let p = g.catalog.photo(PhotoId(id)).unwrap().clone();
        lightcraft_engine::smart::sharded_file_path(g.media.smart_dir.as_ref().unwrap(), &p)
    };
    assert!(proxy.is_file(), "the preview is the photo's smart preview");
    let p = s.photo(id).unwrap();
    assert_eq!(p.width.max(p.height), 64, "the preview's size, as large as it gets");
    s.cloud_preview(id, s.export(demo, r#"{"format": "jpeg", "longEdge": 32}"#.into()).unwrap().bytes, 1, None).unwrap();
    assert_eq!(s.photo(id).unwrap().width.max(s.photo(id).unwrap().height), 64, "a smaller preview doesn't shrink it");
    s.cloud_preview(id, preview.bytes.clone(), 1, None).unwrap();
    assert!(s.render_thumbnail(id, 64).is_ok(), "rendered from its preview");

    // edited before the original is there
    let mut develop: Value = serde_json::from_str(&s.edit_of(id).unwrap().develop).unwrap();
    develop["light"]["exposure"] = json!(0.75);
    let edit = PhotoEdit { develop: develop.to_string(), rating: 3, flag: PhotoFlag::Unflagged, label: None };
    assert!(s.apply_edit(id, edit, "Exposure".into()).unwrap());
    assert!(s.render_thumbnail(id, 64).is_ok());

    // the original arrives (48 px long): the edit is kept, the original is rendered
    let original = s.export(demo, r#"{"format": "jpeg", "longEdge": 48}"#.into()).unwrap();
    std::fs::create_dir_all(place.parent().unwrap()).unwrap();
    std::fs::write(&place, &original.bytes).unwrap();
    s.cloud_original_arrived(id).unwrap();
    assert!(!proxy.exists(), "the preview's smart preview is removed");
    let p = s.photo(id).unwrap();
    assert_eq!(p.width.max(p.height), 48, "its own size now");
    let d: Value = serde_json::from_str(&s.edit_of(id).unwrap().develop).unwrap();
    assert_eq!(d["light"]["exposure"], json!(0.75), "the edit made on the preview stays");
    assert_eq!(s.photo(id).unwrap().rating, 3);
    assert!(s.render_thumbnail(id, 64).is_ok());
    drop(s);
    let _ = std::fs::remove_dir_all(&dir);
}

/// A preset's Kelvin white balance on a cloud photo's preview, whose camera's white isn't known: the picture keeps
/// its colours, the sliders show no change, and the Kelvin value stays for the original. Moving Tint then starts
/// from what is shown. Sharpening is sized for the original, not for the small preview.
#[test]
fn a_kelvin_white_balance_leaves_a_previews_colours_alone() {
    let dir = temp_dir("cloud-kelvin");
    let s = MobileSession::open(dir.join("library").to_string_lossy().to_string(), true).unwrap();
    let demo = s.photos()[0].id;
    let jpeg = s.export(demo, r#"{"format": "jpeg", "longEdge": 320}"#.into()).unwrap().bytes;
    let place = dir.join("library").join("Shutterkeep").join("drive.00000000000000cc").join("DSC_0001.NEF");
    let photo = CloudPhoto {
        path: place.to_string_lossy().to_string(),
        file_name: "DSC_0001.NEF".into(),
        raw: true,
        width: 320,
        height: 213,
        captured: None,
        file_size: 4321,
    };
    let id = s.add_cloud_photos(vec![photo]).unwrap()[0];
    s.cloud_preview(id, jpeg, 1, Some(b"no tags in here".to_vec())).unwrap();
    s.open_photo(id).unwrap();
    let proxy = {
        let g = s.lock();
        lightcraft_engine::smart::file_path(g.media.smart_dir.as_ref().unwrap(), g.catalog.photo(PhotoId(id)).unwrap())
    };
    let facts = lightcraft_engine::smart::decode(&std::fs::read(proxy).unwrap()).unwrap().2.unwrap();
    assert_eq!((facts.raw, facts.native_long, facts.camera_white), (false, Some(6000), None));
    assert!(facts.stands_for_raw() && facts.camera_tone.is_some(), "developed as the raw will be");
    let look = || s.render_thumbnail(id, 160).unwrap().rgba;
    let shot = look();
    let set = |temp: f64, scale: &str| {
        let mut d: Value = serde_json::from_str(&s.edit_of(id).unwrap().develop).unwrap();
        d["wb"] = json!({"mode": "custom", "temp": temp, "tint": 8.0, "scale": scale});
        s.apply_edit(id, PhotoEdit { develop: d.to_string(), rating: 0, flag: PhotoFlag::Unflagged, label: None }, "White Balance".into()).unwrap();
    };
    set(4850.0, "kelvin");
    assert!(look() == shot, "a Kelvin value isn't read on the preview's own scale");
    let value = |c: &str| s.develop_controls().into_iter().find(|x| x.id == c).unwrap().value;
    assert_eq!((value(RELATIVE_TEMP), value("wb.tint")), (0.0, 0.0), "no change shown");
    let kept: Value = serde_json::from_str(&s.edit_of(id).unwrap().develop).unwrap();
    assert_eq!((kept["wb"]["temp"].clone(), kept["wb"]["scale"].clone()), (json!(4850.0), json!("kelvin")), "kept for the original");
    set(4850.0, "legacy");
    assert!(look() != shot, "a value set on the preview still counts");
    drop(s);
    let _ = std::fs::remove_dir_all(&dir);
}

/// The variants of a photo were made on its preview as well: those with a white balance of their own are carried
/// over too, the others stay as they are.
#[test]
fn a_saved_versions_white_balance_is_carried_over_too() {
    use lightcraft_engine::develop::{DevelopSettings, WbScale};
    use lightcraft_engine::pipeline::SourceInfo;
    let raw = SourceInfo { raw: true, as_shot_temp: 5200.0, as_shot_tint: 4.0, ..Default::default() };
    let version = |name: &str, d: DevelopSettings| catalog::Version { name: name.into(), created: "2026-12-27".into(), settings: d.into(), auto: false };
    let plain = version("Variant · Soft", DevelopSettings::default());
    assert!(versions_from_preview(std::slice::from_ref(&plain), &raw).is_none(), "nothing to carry over");
    let mut warm = DevelopSettings::default();
    warm.wb.mode = WbMode::Custom;
    warm.wb.temp = 7500.0;
    let out = versions_from_preview(&[plain.clone(), version("Variant · Warm", warm)], &raw).unwrap();
    assert_eq!(out[0], plain);
    assert_eq!((out[1].name.as_str(), out[1].settings.wb.scale), ("Variant · Warm", WbScale::Kelvin));
    assert!(out[1].settings.wb.temp > 5200.0, "still warmer than as shot: {}", out[1].settings.wb.temp);
    assert!(versions_from_preview(&out, &raw).is_none(), "once");
}

/// A white balance set on a cloud photo's preview (relative: 6500 K / 0 is as shot) becomes the
/// Kelvin value that looks the same on its raw; as shot, Kelvin values and relative raws are left.
#[test]
fn a_white_balance_set_on_the_preview_becomes_kelvin_on_the_raw() {
    use lightcraft_engine::develop::{DevelopSettings, WbScale};
    use lightcraft_engine::pipeline::SourceInfo;
    let raw = SourceInfo { raw: true, as_shot_temp: 5200.0, as_shot_tint: 4.0, ..Default::default() };
    let mut d = DevelopSettings::default();
    assert!(kelvin_from_preview(&d, &raw).is_none(), "as shot stays as shot");
    d.wb.mode = WbMode::Custom;
    d.wb.temp = 6500.0;
    d.wb.tint = 0.0;
    let k = kelvin_from_preview(&d, &raw).unwrap();
    assert_eq!((k.wb.mode, k.wb.scale), (WbMode::Custom, WbScale::Kelvin));
    assert!((k.wb.temp - 5200.0).abs() < 25.0 && (k.wb.tint - 4.0).abs() < 1.0, "the preview's as shot is the raw's: {} {}", k.wb.temp, k.wb.tint);
    d.wb.temp = 8000.0;
    assert!(kelvin_from_preview(&d, &raw).unwrap().wb.temp > 5200.0, "warmer stays warmer");
    assert!(kelvin_from_preview(&d, &SourceInfo { relative_wb: true, ..raw.clone() }).is_none(), "a raw edited relative keeps the value");
    assert!(kelvin_from_preview(&d, &SourceInfo::default()).is_none(), "a rendered original keeps the value");
    d.wb.scale = WbScale::Kelvin;
    assert!(kelvin_from_preview(&d, &raw).is_none(), "already Kelvin");
}

#[test]
fn an_edit_from_another_device_is_one_step_back_to_what_was_here() {
    let dir = temp_dir("edit-record");
    let s = MobileSession::open(dir.join("library").to_string_lossy().to_string(), true).unwrap();
    let id = s.photos()[0].id;
    let before = s.edit_of(id).unwrap();
    let before_rating = s.photo(id).unwrap().rating;

    // the other device's edit: brighter, four stars, a pick, red; plus a field from a newer engine
    let mut develop: Value = serde_json::from_str(&before.develop).unwrap();
    develop["light"]["exposure"] = json!(1.25);
    develop["fromANewerEngine"] = json!({"x": 1});
    let theirs = PhotoEdit { develop: develop.to_string(), rating: 4, flag: PhotoFlag::Pick, label: Some("red".into()) };
    assert!(s.apply_edit(id, theirs.clone(), "From Pixel 8".into()).unwrap());
    assert_eq!(s.history().undo.as_deref(), Some("From Pixel 8"));
    let now = s.edit_of(id).unwrap();
    let d: Value = serde_json::from_str(&now.develop).unwrap();
    assert_eq!(d["light"]["exposure"], json!(1.25));
    assert!(d.get("fromANewerEngine").is_none(), "unknown fields aren't kept");
    assert_eq!((now.rating, now.flag, now.label.as_deref()), (4, PhotoFlag::Pick, Some("red")));
    assert!(s.photo(id).unwrap().edited);

    // the same edit again changes nothing
    assert!(!s.apply_edit(id, theirs, "From Pixel 8".into()).unwrap());

    // Undo brings back what was here before
    s.undo().unwrap();
    let back = s.edit_of(id).unwrap();
    assert_eq!(back.develop, before.develop);
    assert_eq!((back.rating, back.label.clone()), (before_rating, before.label.clone()));

    // a label it doesn't know is an error, and nothing changes
    let bad = PhotoEdit { label: Some("orange".into()), ..back.clone() };
    assert!(s.apply_edit(id, bad, "From Pixel 8".into()).is_err());
    assert_eq!(s.edit_of(id).unwrap().develop, before.develop);
    let _ = std::fs::remove_dir_all(&dir);
}

/// What changed since a moment ago: only the photo edited, not the whole library.
#[test]
fn only_the_photos_changed_since_a_revision_are_listed() {
    let dir = temp_dir("touched-since");
    let lib = dir.join("library").to_string_lossy().to_string();
    let s = MobileSession::open(lib, true).unwrap();
    let ids: Vec<u64> = s.photos().iter().map(|p| p.id).collect();
    assert!(ids.len() >= 2, "the demo library has photos");
    let before = s.catalog_revision();
    assert_eq!(s.photos_touched_since(before), Some(vec![]), "nothing yet");
    let mut develop: Value = serde_json::from_str(&s.edit_of(ids[1]).unwrap().develop).unwrap();
    develop["light"]["exposure"] = json!(0.5);
    let edit = PhotoEdit { develop: develop.to_string(), rating: 2, flag: PhotoFlag::Unflagged, label: None };
    assert!(s.apply_edit(ids[1], edit, "Exposure".into()).unwrap());
    assert_eq!(s.photos_touched_since(before), Some(vec![ids[1]]));
    assert!(s.catalog_revision() > before);
    let _ = std::fs::remove_dir_all(&dir);
}

/// Listing the library remembers settings hashes: every photo still has its own settings' hash, the
/// one it has when asked for alone.
#[test]
fn listed_photos_have_their_own_settings_hash() {
    let develop = |ev: f64| {
        let mut d = lightcraft_engine::develop::DevelopSettings::default();
        d.crop.geometry.angle = ev;
        Arc::new(d)
    };
    let mut hashes = SettingsHashes::default();
    // more kinds than are remembered, met again and again, in changing order
    for i in 0..200usize {
        let d = develop(((i * 7) % 11) as f64);
        assert_eq!(hashes.of(&d), d.hash64(), "photo {i}");
        assert!(hashes.recent.len() <= SettingsHashes::KEPT);
    }
}

/// Photos are developed with a preset beside the user's library: its presets and nothing else of it.
#[test]
fn a_library_for_looks_has_the_presets_and_exports_with_one() {
    let dir = temp_dir("looks");
    let lib = dir.join("library").to_string_lossy().to_string();
    let looks = dir.join("looks").to_string_lossy().to_string();
    // before there is a library: LightCraft's own
    let own = MobileSession::open_looks(dir.join("none").to_string_lossy().into(), lib.clone()).unwrap();
    assert!(own.presets().iter().any(|p| p.builtin) && own.photos().is_empty());

    let s = MobileSession::open(lib.clone(), true).unwrap();
    let id = s.photos()[0].id;
    s.open_photo(id).unwrap();
    s.execute("preset.favorite".into(), json!({"id": "lc.warm-film", "favorite": true}).to_string()).unwrap();
    s.execute("develop.set".into(), json!({"control": "light.exposure", "value": 1.5}).to_string()).unwrap();
    let mine = s.execute("preset.create".into(), json!({"name": "Mine", "group": "Shoots"}).to_string()).unwrap();
    let mine: Value = serde_json::from_str(&mine).unwrap();
    let photo = s.export(id, r#"{"format":"jpeg","quality":90,"longEdge":400}"#.into()).unwrap();
    let file = dir.join("photo.jpg");
    std::fs::write(&file, photo.bytes).unwrap();
    // (the user's library stays open meanwhile)
    let l = MobileSession::open_looks(looks, lib).unwrap();
    assert!(l.photos().is_empty());
    let film = l.presets().into_iter().find(|p| p.id == "lc.warm-film").unwrap();
    assert!(film.favorite && film.builtin);
    let user = l.presets().into_iter().find(|p| p.name == "Mine").unwrap_or_else(|| panic!("{mine}"));
    assert!(!user.builtin && user.group == "Shoots");
    let settings = l.preset_settings(user.id).unwrap();
    assert_eq!(serde_json::from_str::<Value>(&settings).unwrap()["light"]["exposure"], json!(1.5));
    assert!(l.preset_settings("no such".into()).is_err());

    let id = l.import(vec![file.to_string_lossy().into()], false, true).unwrap().imported[0];
    let opts = || r#"{"format":"jpeg","quality":90,"longEdge":200}"#.to_string();
    let plain = l.export(id, opts()).unwrap();
    let full = l.export_look(id, opts(), settings.clone(), 100.0).unwrap();
    let half = l.export_look(id, opts(), settings.clone(), 50.0).unwrap();
    let none = l.export_look(id, opts(), settings, 0.0).unwrap();
    assert_eq!(full.width.max(full.height), 200);
    assert_ne!(full.bytes, plain.bytes);
    assert_ne!(full.bytes, half.bytes);
    assert_eq!(none.bytes, plain.bytes);
    // the photo itself stays as it was
    assert_eq!(l.export(id, opts()).unwrap().bytes, plain.bytes);
    assert!(l.export_look(id, opts(), "[1]".into(), 100.0).is_err());
    let (a, b) = (l.try_preset(id, film.id.clone(), 100.0, 128).unwrap(), l.try_preset(id, film.id, 20.0, 128).unwrap());
    assert!(a.rgba != b.rgba && a.width.max(a.height) <= 128);
    drop(s);
    let _ = std::fs::remove_dir_all(&dir);
}

/// Real NEFs with a look, by hand: `LOOK_NEFS=dir OUT=dir cargo test --release -p lightcraft-android real_nefs -- --nocapture`.
#[test]
fn real_nefs_are_developed_with_a_look() {
    let (Some(nefs), Some(out)) = (std::env::var_os("LOOK_NEFS"), std::env::var_os("OUT")) else { return };
    let dir = temp_dir("look-nefs");
    for f in std::fs::read_dir(nefs).unwrap().flatten().map(|f| f.path()).filter(|f| f.extension().is_some_and(|e| e == "NEF")) {
        let t = std::time::Instant::now();
        let work = dir.join(f.file_stem().unwrap());
        let l = MobileSession::open_looks(work.to_string_lossy().into(), "/nowhere".into()).unwrap();
        let r = l.import(vec![f.to_string_lossy().into()], false, true).unwrap();
        let Some(&id) = r.imported.first() else { println!("{f:?}: {:?}", r.failed); continue };
        let look = l.preset_settings("lc.warm-film".into()).unwrap();
        match l.export_look(id, std::env::var("OPT").unwrap_or_else(|_| r#"{"format":"jpeg","quality":92,"longEdge":2048}"#.into()), look, 100.0) {
            Ok(e) => {
                println!("{f:?}: {}x{} {} bytes, {:?}", e.width, e.height, e.bytes.len(), t.elapsed());
                std::fs::write(std::path::Path::new(&out).join(f.file_stem().unwrap()).with_extension("jpg"), e.bytes).unwrap();
            }
            Err(e) => println!("{f:?}: {e}"),
        }
    }
    let _ = std::fs::remove_dir_all(&dir);
}

/// A Lightroom preset with a subject and a background mask, on a photo whose subject the phone found:
/// each half of the photo gets its own mask's change, in a preview and in an export, and nothing is
/// asked of a preset without one.
#[test]
fn a_presets_masks_use_the_photos_own_subject() {
    let dir = temp_dir("selections");
    let s = MobileSession::open_looks(dir.join("looks").to_string_lossy().into(), dir.join("none").to_string_lossy().into()).unwrap();
    assert!(s.presets().iter().all(|p| p.selects.is_empty()), "none of LightCraft's own needs a model");
    let correction = |sub: &str, cat: &str, ev: &str| {
        format!(
            r#"<rdf:li><rdf:Description crs:What="Correction" crs:CorrectionAmount="1" crs:LocalExposure2012="{ev}"><crs:CorrectionMasks><rdf:Seq>
<rdf:li crs:What="Mask/Image" crs:MaskSubType="{sub}" crs:MaskSubCategoryID="{cat}"/></rdf:Seq></crs:CorrectionMasks></rdf:Description></rdf:li>"#
        )
    };
    let xmp = format!(
        r#"<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description rdf:about=""
 xmlns:crs="http://ns.adobe.com/camera-raw-settings/1.0/" crs:Vibrance="+5"><crs:Name><rdf:Alt><rdf:li xml:lang="x-default">Halves</rdf:li></rdf:Alt></crs:Name>
<crs:MaskGroupBasedCorrections><rdf:Seq>{}{}</rdf:Seq></crs:MaskGroupBasedCorrections></rdf:Description></rdf:RDF></x:xmpmeta>"#,
        correction("1", "0", "0.4"),
        correction("0", "22", "-0.4")
    );
    let file = dir.join("halves.xmp");
    std::fs::write(&file, xmp).unwrap();
    s.execute("preset.import".into(), json!({"paths": [file]}).to_string()).unwrap();
    let preset = s.presets().into_iter().find(|p| p.name == "Halves").unwrap();
    assert_eq!(preset.selects, ["subject"]);
    let look = s.preset_settings(preset.id.clone()).unwrap();
    assert_eq!(s.look_selections(look.clone()), ["subject"]);
    assert!(s.look_selections("{}".into()).is_empty() && s.look_selections("nonsense".into()).is_empty());

    let lib = MobileSession::open(dir.join("library").to_string_lossy().into(), true).unwrap();
    let made = lib.export(lib.photos()[0].id, r#"{"format":"jpeg","quality":90,"longEdge":600}"#.into()).unwrap();
    drop(lib);
    let photo = dir.join("photo.jpg");
    std::fs::write(&photo, made.bytes).unwrap();
    let id = s.import(vec![photo.to_string_lossy().into()], false, true).unwrap().imported[0];
    // the subject is the left half
    let logits: Vec<f32> = (0..64 * 64).map(|i| if i % 64 < 32 { 12.0 } else { -12.0 }).collect();
    let seg = serde_json::to_string(&lightcraft_engine::develop::SegMask::from_logits(64, &logits)).unwrap();
    assert!(!s.has_selection(id, "subject".into()));
    assert!(s.set_selection(id, "dog".into(), seg.clone()).is_err() && s.set_selection(id, "subject".into(), "x".into()).is_err());
    s.set_selection(id, "subject".into(), seg).unwrap();
    assert!(s.has_selection(id, "subject".into()));
    // how bright the left or the right of it is (a strip in the middle left out)
    let half = |img: &RenderedImage, right: bool| {
        let (mut sum, mut n) = (0u64, 0u64);
        for (i, px) in img.rgba.chunks_exact(4).enumerate() {
            let x = (i as u32 % img.width) as f32 / img.width as f32;
            if if right { x > 0.55 } else { x < 0.45 } {
                sum += px[..3].iter().map(|v| u64::from(*v)).sum::<u64>();
                n += 3;
            }
        }
        sum as f64 / n as f64
    };
    let was = s.try_preset(id, preset.id.clone(), 0.0, 300).unwrap();
    let seen = s.try_preset(id, preset.id.clone(), 100.0, 300).unwrap();
    assert!(half(&seen, false) > half(&was, false) * 1.15, "the subject is brighter: {} was {}", half(&seen, false), half(&was, false));
    assert!(half(&seen, true) < half(&was, true) * 0.85, "all the rest is darker: {} was {}", half(&seen, true), half(&was, true));
    let opts = r#"{"format":"png","longEdge":300}"#;
    let out = s.export_look(id, opts.into(), look, 100.0).unwrap();
    let plain = s.export(id, opts.into()).unwrap();
    assert_ne!(out.bytes, plain.bytes);
    // applied, it is in the photo's own edits, and one step back takes it out
    s.open_photo(id).unwrap();
    s.apply_preset(preset.id, 100.0).unwrap();
    assert_eq!(s.masks(id).len(), 2);
    s.undo().unwrap();
    assert!(s.masks(id).is_empty());

    // copied to another photo, whose subject is on the right: that is what gets brighter there
    s.apply_preset(s.presets().into_iter().find(|p| p.name == "Halves").unwrap().id, 100.0).unwrap();
    s.execute("develop.copy".into(), json!({"groups": ["masks"]}).to_string()).unwrap();
    assert_eq!((s.copied_selects(), s.copied_from()), (vec!["subject".to_string()], Some(id)));
    let other_file = dir.join("other.png");
    std::fs::write(&other_file, plain.bytes).unwrap();
    let other = s.import(vec![other_file.to_string_lossy().into()], false, true).unwrap().imported[0];
    s.open_photo(other).unwrap();
    assert_eq!(s.previous_selects(vec!["masks".into()]).unwrap(), ["subject"]);
    assert!(s.previous_selects(vec!["light".into()]).unwrap().is_empty() && s.previous_selects(vec!["nonsense".into()]).is_err());
    // (nobody has looked yet: no mask, rather than the other photo's)
    let was = s.render_reset_thumbnail(other, "import".into(), None, 300).unwrap();
    assert_eq!(s.render_previous_thumbnail(other, vec!["masks".into()], 300).unwrap().rgba, was.rgba);
    let logits: Vec<f32> = logits.iter().map(|v| -v).collect();
    let seg = serde_json::to_string(&lightcraft_engine::develop::SegMask::from_logits(64, &logits)).unwrap();
    s.set_selection(other, "subject".into(), seg).unwrap();
    let out: Value = serde_json::from_str(&s.execute("develop.paste".into(), json!({"ids": [other], "anew": true}).to_string()).unwrap()).unwrap();
    assert_eq!((&out["changed"], &out["without"]), (&json!(1), &Value::Null), "{out}");
    assert_eq!(s.masks(other).len(), 2);
    let photo: Value = serde_json::from_str(&s.execute("photo.inspect".into(), json!({"id": other}).to_string()).unwrap()).unwrap();
    let seen = s.render_reset_thumbnail(other, "import".into(), Some(photo["develop"].to_string()), 300).unwrap();
    assert!(half(&seen, true) > half(&was, true) * 1.15, "its own subject is brighter: {} was {}", half(&seen, true), half(&was, true));
    assert!(half(&seen, false) < half(&was, false) * 0.85, "all the rest is darker: {} was {}", half(&seen, false), half(&was, false));
    assert!(s.parts_not_there(other, vec!["subject".into(), "hair".into()]).is_empty());
    drop(s);
    let _ = std::fs::remove_dir_all(&dir);
}

/// A stand-in for the phone's model: the cell's colours, a fifth darker.
struct Darker(std::sync::atomic::AtomicUsize);

impl noise::NoiseRunner for Darker {
    fn run(&self, input: Vec<u8>) -> noise::NoiseAnswer {
        self.0.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let v: Vec<f32> = input.chunks_exact(4).map(|b| f32::from_le_bytes(b.try_into().unwrap())).collect();
        let t = ((v.len() / 4) as f64).sqrt() as usize;
        assert_eq!(t as u32, noise::noise_model().tile);
        let (plane, side) = (t * t, 2 * t);
        let mut out = vec![0u8; 12 * side * side];
        for i in 0..side * side {
            let cell = (i / side / 2) * t + (i % side) / 2;
            for (c, p) in [0, plane, 3 * plane].into_iter().enumerate() {
                out[4 * (c * side * side + i)..][..4].copy_from_slice(&(v[p + cell] * 0.8).to_le_bytes());
            }
        }
        noise::NoiseAnswer { output: out, problem: None }
    }
}

#[test]
fn the_noise_of_raws_is_removed_with_the_apps_model() {
    use lightcraft_raw::*;
    let dir = temp_dir("noise");
    let (w, h) = (900usize, 700usize);
    let raw = RawImage {
        format: RawFormat::Dng,
        width: w,
        height: h,
        cpp: 1,
        data: RawData::U16((0..w * h).map(|i| 2000 + ((i % w) * 9) as u16).collect()),
        cfa: Some(Cfa::bayer("RGGB").unwrap()),
        bits: 14,
        black: BlackLevel::uniform(256.0),
        white: vec![16000.0],
        active_area: Rect::new(0, 0, w, h),
        crop: Rect::new(0, 0, w, h),
        orientation: lightcraft_geom::Orientation::Normal,
        color: ColorData {
            illuminant: [17, 21],
            color_matrix: [Some(lightcraft_color::Mat3([[0.9, 0.2, -0.15], [-0.3, 1.25, 0.08], [0.02, -0.12, 0.85]])), None],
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
    let one = write_dng(&raw, &DngWriteOptions::default()).unwrap();
    std::fs::write(dir.join("one.dng"), &one).unwrap();
    std::fs::write(dir.join("two.dng"), write_dng(&RawImage { data: RawData::U16((0..w * h).map(|i| 3000 + ((i % w) * 8) as u16).collect()), ..raw }, &DngWriteOptions::default()).unwrap()).unwrap();
    let runner = Arc::new(Darker(Default::default()));
    noise::noise_setup(dir.join("models").to_string_lossy().into_owned(), runner.clone(), true);
    let s = MobileSession::open(dir.join("library").to_string_lossy().into_owned(), true).unwrap();
    s.noise_limit(2).unwrap();
    let paths: Vec<String> = ["one.dng", "two.dng"].iter().map(|f| dir.join(f).to_string_lossy().into_owned()).collect();
    s.run("library.import", json!({ "paths": paths })).unwrap();
    let photos = s.photos();
    let raws: Vec<u64> = photos.iter().filter(|p| p.file_name.ends_with(".dng") && p.raw).map(|p| p.id).collect();
    let other = photos.iter().find(|p| !p.raw).unwrap().id;
    assert_eq!(raws.len(), 2);
    let id = raws[0];

    let mut all = raws.clone();
    all.push(other);
    assert_eq!(s.count_raws(all.clone()), 2);
    let set = s.set_noise(all.clone(), true, None).unwrap();
    assert_eq!((set.changed, set.others), (2, 1));
    let info = s.noise_pump(id, false, true).unwrap();
    assert_eq!((info.stage, info.amount), (noise::NoiseStage::NoModel, 75.0));
    assert_eq!(s.noise_pump(other, false, true).unwrap().stage, noise::NoiseStage::NotRaw);
    let failed = s.export(id, r#"{"format":"jpeg"}"#.into()).unwrap_err().to_string();
    assert!(failed.contains("isn't here yet"), "{failed}");

    // the model arrives (nothing looks inside it but the app)
    let file = dir.join("models").join(noise::noise_model().path);
    std::fs::create_dir_all(file.parent().unwrap()).unwrap();
    std::fs::write(&file, "a stand-in!!").unwrap();
    s.noise_model_changed();
    let view = || s.render_view(id, 300, 300, false, false, None).unwrap().rgba;
    let without = || s.render_view_aided(id, 300, 300, false, ViewAid { control: None, without: vec!["noise".into()] }).unwrap().rgba;
    let bright = |v: &[u8]| v.iter().map(|&x| u64::from(x)).sum::<u64>() as f64 / v.len() as f64;
    s.open_photo(id).unwrap();
    let plain = bright(&view());
    let wait = |id: u64| {
        let end = std::time::Instant::now() + std::time::Duration::from_secs(60);
        loop {
            let i = s.noise_pump(id, false, true).unwrap();
            if i.stage == noise::NoiseStage::Ready {
                return i;
            }
            assert!(std::time::Instant::now() < end, "{i:?}");
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    };
    let ready = wait(id);
    assert!(ready.generation > info.generation);
    let clean = bright(&view());
    assert!(clean < plain - 2.0, "{plain} became {clean}");
    assert!((bright(&without()) - plain).abs() < 0.5, "held, the photo is as it was");
    assert_eq!(s.noise_cache().unwrap().photos, 1, "the other photo waits until it is opened or saved");

    // one step back, one forth; off and on again keeps the amount
    s.set_noise(vec![id], true, Some(40.0)).unwrap();
    s.set_noise(vec![id], false, None).unwrap();
    assert_eq!(s.noise_pump(id, false, true).unwrap().stage, noise::NoiseStage::Off);
    let on = s.set_noise(vec![id], true, None).unwrap();
    assert_eq!(s.noise_pump(id, false, true).unwrap().amount, 40.0);
    assert!(s.undo_at(on.mark).unwrap());
    assert_eq!(s.noise_pump(id, false, true).unwrap().stage, noise::NoiseStage::Off);

    // a photo that was never opened is cleaned when it is saved
    let runs = runner.0.load(std::sync::atomic::Ordering::Relaxed);
    s.export(raws[1], r#"{"format":"jpeg"}"#.into()).unwrap();
    assert!(runner.0.load(std::sync::atomic::Ordering::Relaxed) > runs);
    assert_eq!(s.noise_cache().unwrap().photos, 2);
    s.noise_clear().unwrap();
    assert_eq!(s.noise_cache().unwrap().photos, 0);
    // and so is one in a library of its own (a client's album, saved in the background)
    let s2 = MobileSession::open(dir.join("work").to_string_lossy().into_owned(), false).unwrap();
    s2.run("library.import", json!({ "paths": [paths[0]] })).unwrap();
    let id2 = s2.photos()[0].id;
    s2.set_noise(vec![id2], true, None).unwrap();
    s2.export(id2, r#"{"format":"jpeg"}"#.into()).unwrap();
    assert_eq!(s2.noise_cache().unwrap().photos, 1);
    drop((s, s2));
    let _ = std::fs::remove_dir_all(&dir);
}
