use super::*;
use std::path::PathBuf;

fn fixture() -> Vec<u8> {
    let path = std::env::var_os("ALLDOC_FONT_TEST_FILE").map(PathBuf::from).unwrap_or_else(||
        Path::new(env!("CARGO_MANIFEST_DIR")).join("../vendor/wordcraft/assets/fonts/SourceSans3-Regular.ttf"));
    std::fs::read(path).expect("existing SourceSans3-Regular.ttf fixture must be available")
}
struct Owned(PathBuf);
impl Owned {
    fn new() -> Self {
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let stamp = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_nanos();
        let root = std::env::current_dir().unwrap().join(".tmp").join(format!("managed-font-{}-{stamp}-{}",
            std::process::id(), NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)));
        std::fs::create_dir_all(&root).unwrap(); Self(root)
    }
    fn snapshot(&self, bytes: &[u8]) -> (std::path::PathBuf, String) {
        let sha = digest(bytes);
        let name = format!("{sha}.ttf");
        let generation = digest(format!("{sha}\n").as_bytes());
        std::fs::write(self.0.join(&name), bytes).unwrap();
        let manifest = self.0.join("manifest.tsv");
        std::fs::write(&manifest, format!("ALLDOC-FONTS\t1\n{generation}\n{sha}\t{}\t{name}\n", bytes.len())).unwrap();
        (manifest, generation)
    }
}
impl Drop for Owned { fn drop(&mut self) { let _ = std::fs::remove_dir_all(&self.0); } }

#[test]
fn inspector_reads_actual_family_style_and_collection_identity() {
    let value = inspect(&fixture()).unwrap();
    assert_eq!(value["format"], "TTF");
    assert_eq!(value["faces"].as_array().unwrap().len(), 1);
    let face = &value["faces"][0];
    assert_eq!(face["family"], "Source Sans 3");
    assert_eq!(face["weight"], 400);
    assert_eq!(face["italic"], false);
    assert_eq!(face["collectionIndex"], 0);
}

#[test]
fn variation_table_uses_the_matched_collection_face() {
    // Two directory-only TTC faces share bytes. Only the second declares fvar.
    let mut data = b"ttcf\0\x01\0\0\0\0\0\x02\0\0\0\x14\0\0\0\x20".to_vec();
    data.extend_from_slice(&[0,1,0,0, 0,0, 0,0, 0,0, 0,0]);
    data.extend_from_slice(&[0,1,0,0, 0,1, 0,16, 0,0, 0,0]);
    data.extend_from_slice(b"fvar");
    data.extend_from_slice(&[0,0,0,0, 0,0,0,60, 0,0,0,16]);
    data.extend_from_slice(&[0,1,0,0, 0,16, 0,2, 0,0, 0,20, 0,0, 0,4]);
    assert_eq!(face_has_fvar(&data, 0), Some(false));
    assert_eq!(face_has_fvar(&data, 1), Some(true));
    assert_eq!(face_has_fvar(&data, 2), None);
    assert_eq!(face_has_fvar(&data[..60], 1), None);
    assert_eq!(face_has_fvar(&fixture(), 0), Some(false));
}

#[test]
fn snapshot_validates_body_and_generation_before_publication() {
    let owned = Owned::new();
    let bytes = fixture();
    let (manifest, generation) = owned.snapshot(&bytes);
    let loaded = load_snapshot(&manifest, &generation).unwrap();
    assert_eq!(loaded.generation, generation);
    assert_eq!(loaded.fonts.len(), 1);
    assert_eq!(loaded.fonts[0].bytes.as_slice(), bytes);
    assert!(load_snapshot(&manifest, &"0".repeat(64)).is_err());
    let mut changed = bytes.clone();
    let last = changed.len() - 1; changed[last] ^= 1;
    std::fs::write(owned.0.join(format!("{}.ttf", digest(&bytes))), changed).unwrap();
    assert!(load_snapshot(&manifest, &generation).unwrap_err().contains("identity"));
}

#[test]
fn snapshot_rejects_external_path_and_duplicate_entry_without_reading_them() {
    let owned = Owned::new();
    let bytes = fixture();
    let (manifest, generation) = owned.snapshot(&bytes);
    let original = std::fs::read_to_string(&manifest).unwrap();
    let entry = original.lines().last().unwrap();
    std::fs::write(&manifest, format!("{original}{entry}\n")).unwrap();
    assert!(load_snapshot(&manifest, &generation).is_err());
    let external = original.replace(&format!("{}.ttf", digest(&bytes)), "../unrelated.ttf");
    std::fs::write(&manifest, external).unwrap();
    assert!(load_snapshot(&manifest, &generation).unwrap_err().contains("filename"));
}

#[test]
fn empty_generation_is_valid_and_distinct_from_missing_configuration() {
    let owned = Owned::new();
    let generation = digest(&[]);
    let manifest = owned.0.join("manifest.tsv");
    std::fs::write(&manifest, format!("ALLDOC-FONTS\t1\n{generation}\n")).unwrap();
    let value = load_snapshot(&manifest, &generation).unwrap();
    assert!(value.fonts.is_empty());
    assert_eq!(value.generation, generation);
}

#[test]
fn observations_keep_distinct_body_identity_and_truthful_origin() {
    let owned = Owned::new();
    let original = fixture();
    // Legal trailing padding changes file identity without changing the face metadata.
    let mut embedded = original.clone(); embedded.extend_from_slice(&[0; 4]);
    let mut bundled = original.clone(); bundled.extend_from_slice(&[0; 8]);
    assert_eq!(inspect(&original).unwrap(), inspect(&embedded).unwrap());
    assert_eq!(inspect(&original).unwrap(), inspect(&bundled).unwrap());
    let (manifest, generation) = owned.snapshot(&original);
    configure(Some(&manifest), Some(&generation)).unwrap();
    note_embedded(&original);
    note_embedded(&embedded);
    for (bytes, bundled) in [(&original, false), (&embedded, false), (&bundled, true)] {
        record("Requested family", 400, false, "Source Sans 3", "Regular", 400.0, false,
            bytes, 0, Some(false), Some(false), bundled, "SUBSTITUTE");
    }
    let value: Value = serde_json::from_slice(&report().unwrap()).unwrap();
    let observations = value["observations"].as_array().unwrap();
    assert_eq!(observations.len(), 3);
    let hashes: BTreeSet<_> = observations.iter().map(|v| v["sha256"].as_str().unwrap()).collect();
    assert_eq!(hashes.len(), 3);
    let origins: BTreeSet<_> = observations.iter().map(|v| v["origin"].as_str().unwrap()).collect();
    assert_eq!(origins, BTreeSet::from(["BUNDLED", "EMBEDDED", "UNKNOWN"]));
    let collision = observations.iter().find(|v| v["sha256"] == digest(&original)).unwrap();
    assert_eq!(collision["origin"], "UNKNOWN");
    assert!(observations.iter().all(|v| v["familyMatch"] == "SUBSTITUTE" && v["faceMatch"] == "EXACT_ATTRIBUTES"));
    assert_eq!(value["scope"], "CURRENT_LAYOUT_PRIMARY_FACES");
}

#[test]
fn origin_requires_one_unambiguous_source() {
    assert_eq!(observed_origin(false, true, false), "MANAGED");
    for evidence in [(false, false, false), (true, true, false), (true, false, true),
        (false, true, true), (true, true, true)] {
        assert_eq!(observed_origin(evidence.0, evidence.1, evidence.2), "UNKNOWN");
    }
}

#[test]
fn long_names_truncate_report_without_losing_previous_usable_observations() {
    let mut observed = Observed::default();
    observed.insert("first".into(), json!({"requestedFamily":"Source Sans 3"}));
    // Quotes and backslashes exercise encoded bytes, not just source string length.
    let name = "\\\"".repeat(2048);
    for index in 0..MAX_OBSERVATIONS {
        observed.insert(format!("long-{index}"), json!({"requestedFamily":name,
            "resolvedFamily":name,"resolvedStyle":name,"index":index}));
    }
    assert!(observed.truncated);
    assert!(observed.entries.len() > 1 && observed.entries.len() < MAX_OBSERVATIONS);
    let wire = encode_report(&"f".repeat(64), &observed).unwrap();
    assert!(wire.len() <= MAX_REPORT_BYTES);
    let report: Value = serde_json::from_slice(&wire).unwrap();
    assert_eq!(report["truncated"], true);
    assert_eq!(report["observations"].as_array().unwrap().len(), observed.entries.len());
    assert_eq!(report["observations"][0]["requestedFamily"], "Source Sans 3");
}

// Compare the public capture/draw path with the ordinary recorder in an isolated
// process: configure() is deliberately once-only and other tests use it too.
#[test]
fn bounded_reader_replay_matches_fresh_reports() {
    const CHILD: &str = "ALLDOC_BOUNDED_READER_TEST_CHILD";
    if std::env::var_os(CHILD).is_none() {
        let status = std::process::Command::new(std::env::current_exe().unwrap())
            .args(["bounded_reader_replay_matches_fresh_reports", "--nocapture"])
            .env(CHILD, "1").status().unwrap();
        assert!(status.success());
        return;
    }
    configure(None, None).unwrap();
    let snapshot = snapshot().unwrap();
    let sources: Vec<_> = (0..=MAX_OBSERVATIONS).map(|i|
        DeckFontBytes::Owned(Arc::new(vec![i as u8; 4]))).collect();
    let bundled = DeckFontBytes::Static(b"static");
    type Event<'a> = (&'a DeckFontBytes, String, f32);
    let emit = |events: &[Event<'_>], mut fresh: Option<&mut Observed>| {
        for (body, name, weight) in events {
            let static_body = matches!(**body, DeckFontBytes::Static(_));
            if let Some(acc) = fresh.as_deref_mut() {
                record_into(acc, snapshot, name, 400, false, "Actual", "Regular", *weight,
                    false, body.bytes(), 0, None, None, static_body, "SUBSTITUTE");
            } else {
                record_deck(name, 400, false, "Actual", "Regular", *weight,
                    false, (*body).clone(), 0, None, None, static_body, "SUBSTITUTE");
            }
        }
    };
    let compare = |selection: &[Event<'_>], proof: &[Event<'_>], draw: &[Event<'_>],
                   high_truncated: bool, low_truncated: bool| {
        let (_, _, seeds) = capture_reader_fonts(
            || { emit(selection, None); Ok(()) },
            || { emit(proof, None); Ok(()) },
        ).unwrap();
        for seed in [&seeds.high, &seeds.low] {
            assert!(seed.pins.keys().eq(seed.observed.hashes.keys()));
            for (key, pin) in &seed.pins {
                assert_eq!(*key, (pin.bytes().as_ptr() as usize, pin.bytes().len()));
            }
        }
        for high in [true, false, false, true] {
            let mut fresh = Observed::default();
            if high { emit(selection, Some(&mut fresh)); }
            emit(proof, Some(&mut fresh));
            emit(draw, Some(&mut fresh));
            let (_, bytes) = draw_with_reader_fonts(&seeds, high, || {
                emit(draw, None); Ok(())
            }).unwrap();
            assert_eq!(fresh.truncated, if high { high_truncated } else { low_truncated });
            assert_eq!(bytes, encode_report(&snapshot.generation, &fresh).unwrap());
        }
    };

    let overlap: Vec<_> = sources[..65].iter().map(|body| (body, "shared".into(), 400.0)).collect();
    let priority = [(&sources[0], "shared".into(), 400.25), (&bundled, "selection".into(), 400.0)];
    compare(&priority, &overlap, &overlap, false, false);

    let invalid = [(&bundled, "bad\nname".into(), 400.0)];
    compare(&invalid, &overlap, &[], true, false);
    compare(&[], &invalid, &overlap, true, true);

    // The late body fits only in low. Reverse names to distinguish encounter
    // order from sorted order when deciding which entries survive.
    let cap: Vec<_> = sources[..MAX_OBSERVATIONS].iter().enumerate().map(|(i, body)|
        (body, format!("face-{:03}", MAX_OBSERVATIONS - i), 400.0)).collect();
    compare(&[(&bundled, "first".into(), 400.0)], &cap, &[], true, false);
    let overflow = [(&sources[MAX_OBSERVATIONS], "last".into(), 400.0)];
    compare(&[], &cap, &overflow, true, true);

    let long: Vec<_> = (0..64).rev().map(|i|
        (&bundled, format!("{i:02}{}", "\"".repeat(4000)), 400.0)).collect();
    compare(&long[..8], &long[8..], &priority, true, true);

    assert!(capture_reader_fonts(|| Ok(()), || {
        emit(&priority, None);
        Err::<(), _>("cancelled".to_owned())
    }).is_err());
    let (_, _, clean) = capture_reader_fonts(|| Ok(()), || Ok(())).unwrap();
    let _ = std::panic::catch_unwind(|| {
        let _ = draw_with_reader_fonts::<()>(&clean, true, || {
            emit(&priority, None); panic!("aborted draw")
        });
    });
    let (_, bytes) = draw_with_reader_fonts(&clean, false, || Ok(())).unwrap();
    assert_eq!(bytes, encode_report(&snapshot.generation, &Observed::default()).unwrap());
}
