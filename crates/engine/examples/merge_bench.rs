//! Time and memory of a full-size photo merge, stage by stage:
//! `cargo run --release -p lightcraft-engine --example merge_bench -- hdr|pano MAX_EDGE|full photo...`
//! (Linux: resident memory is read from `/proc`.)

use std::sync::{Arc, Mutex};
use std::time::Instant;

use lightcraft_catalog::PhotoId;
use lightcraft_engine::merge::{MergeFinish, MergeJob, MergeKind};
use lightcraft_merge::{Deghost, HdrOptions, PanoOptions};

fn status_mb(key: &str) -> usize {
    let s = std::fs::read_to_string("/proc/self/status").unwrap_or_default();
    s.lines().find(|l| l.starts_with(key)).and_then(|l| l.split_whitespace().nth(1)).and_then(|v| v.parse::<usize>().ok()).unwrap_or(0) / 1024
}

fn main() {
    let mut args = std::env::args().skip(1);
    let kind = args.next().unwrap_or_default();
    let edge = args.next().and_then(|v| v.parse::<usize>().ok());
    let sources: Vec<(PhotoId, String)> = args.enumerate().map(|(i, p)| (PhotoId(i as u64 + 1), p)).collect();
    let hdr = HdrOptions { align: true, deghost: Deghost::Low };
    let kind = if kind == "pano" { MergeKind::Panorama { pano: PanoOptions::default() } } else { MergeKind::Hdr { hdr } };
    let job = MergeJob {
        kind,
        finish: MergeFinish { max_edge: edge, ..MergeFinish::default() },
        sources,
        preview: None,
        read: Arc::new(|p: &str| std::fs::read(p).map_err(|e| e.to_string())),
    };
    let began = Instant::now();
    let last = Mutex::new(String::new());
    let r = job.run(&|f, stage| {
        let mut l = last.lock().unwrap_or_else(|e| e.into_inner());
        if *l != stage {
            println!("{:6.1} s  {:3.0} %  {stage}: {} MB now, {} MB at most", began.elapsed().as_secs_f32(), f * 100.0, status_mb("VmRSS"), status_mb("VmHWM"));
            *l = stage.to_string();
        }
        true
    });
    match r {
        Ok(o) => println!("{:6.1} s  done: DNG {} MB, {} MB at most; {}", began.elapsed().as_secs_f32(), o.dng.len() >> 20, status_mb("VmHWM"), o.info),
        Err(e) => println!("failed: {e}"),
    }
}
