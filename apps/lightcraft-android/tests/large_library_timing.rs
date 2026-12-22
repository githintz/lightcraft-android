//! How long a phone-sized library (85,000 Shutterkeep photos) takes to open and list. Ignored by
//! default (slow): `cargo test -p lightcraft-android --release --test large_library_timing -- --ignored --nocapture`.

use std::time::Instant;

use lightcraft_android::{CloudPhoto, MobileSession};

#[test]
#[ignore]
fn opening_a_large_library() {
    let dir = std::env::temp_dir().join(format!("lc-large-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.to_string_lossy().to_string();
    {
        let s = MobileSession::open(path.clone(), false).unwrap();
        let t = Instant::now();
        for chunk in 0..85 {
            let photos = (0..1000)
                .map(|i| {
                    let n = chunk * 1000 + i;
                    CloudPhoto {
                        path: format!("{path}/originals/DSC_{n:05}.NEF"),
                        file_name: format!("DSC_{n:05}.NEF"),
                        raw: true,
                        width: 8256,
                        height: 5504,
                        captured: Some(format!("20{:02}-{:02}-{:02}T10:{:02}:00", 10 + n % 15, 1 + n % 12, 1 + n % 28, n % 60)),
                        file_size: 45_000_000,
                    }
                })
                .collect();
            s.add_cloud_photos(photos).unwrap();
        }
        println!("added 85000 in {:?}", t.elapsed());
        drop(s);
    }
    for e in std::fs::read_dir(&dir).unwrap().flatten() {
        let m = e.metadata().unwrap();
        println!("{} {}", e.file_name().to_string_lossy(), if m.is_dir() { "dir".to_string() } else { m.len().to_string() });
    }
    for round in 0..2 {
        let t = Instant::now();
        let s = MobileSession::open(path.clone(), false).unwrap();
        let opened = t.elapsed();
        let t = Instant::now();
        let n = s.photos().len();
        let listed = t.elapsed();
        let t = Instant::now();
        let _ = s.library_overview();
        println!("round {round}: open {opened:?}, photos() {listed:?} ({n}), overview {:?}", t.elapsed());
    }
    let _ = std::fs::remove_dir_all(&dir);
}
