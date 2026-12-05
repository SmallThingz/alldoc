use super::*;
use super::super::decode_iwa;

const BODY_REF: &[u8] = b"\x22\x02\x08\x2a";
const BOTH_REFS: &[u8] = b"\x22\x02\x08\x2a\x3a\x02\x08\x07";
const BODY: &[u8] = b"\x08\x00\x1a\x03yes";

#[test]
fn literal_iwa_keeps_order_unicode_and_empty_occurrences() {
    // One literal Snappy chunk. Storage 42 precedes root 1 and settings 7.
    // The root includes the TP -> TSA -> TSK base-message chain.
    const IWA: &[u8] = &[
        0x00, 0x40, 0x00, 0x00, 0x3d, 0xf0, 0x3c,
        0x09, 0x08, 0x2a, 0x12, 0x05, 0x08, 0xd1, 0x0f, 0x18, 0x11,
        0x08, 0x00, 0x1a, 0x05, 0x20, 0x41, 0xcc, 0x81, 0x0a,
        0x1a, 0x00, 0x1a, 0x04, 0xf0, 0x9f, 0x98, 0x80,
        0x09, 0x08, 0x01, 0x12, 0x05, 0x08, 0x90, 0x4e, 0x18, 0x0c,
        0x22, 0x02, 0x08, 0x2a, 0x3a, 0x02, 0x08, 0x07, 0x7a, 0x02, 0x0a, 0x00,
        0x09, 0x08, 0x07, 0x12, 0x05, 0x08, 0x9c, 0x4e, 0x18, 0x02,
        0x08, 0x01,
    ];
    let mut cancel = || false;
    let mut cx = Context::new(&mut cancel);
    let archive = decode_iwa(IWA, &mut cx).unwrap();
    assert_eq!(extract_pages_body("Index/Document.iwa", &archive, &mut cx).unwrap(),
        Some(vec![" A\u{0301}\n", "", "😀"]));
}

#[test]
fn only_root_reference_and_target_fields_contribute() {
    let mut archive = member(
        b"\x1a\x02\x08\x09\x22\x02\x08\x2a",
        b"\x1a\x03yes\x2a\x04\x1a\x02no\x08\x00\xb2\x01\x00",
    );
    // Another document object, a BODY decoy, an anonymous future envelope,
    // and a named decoy with an unknown archive and message header field.
    record(&mut archive, Some(3), b"", &[(10_000, b"\x22\x02\x08\x09", b"")]);
    record(&mut archive, Some(9), b"", &[(2_001, b"\x08\x00\x1a\x02no", b"")]);
    record(&mut archive, None, b"\x20\x01", &[(2_001, b"\xff", b"\x60\x01")]);
    record(&mut archive, Some(11), b"\x20\x01", &[(2_001, b"\xff", b"\x60\x01")]);
    assert_eq!(extract(&archive).unwrap(), Some(vec!["yes"]));

    let mut cancel = || false;
    for name in ["Document.iwa", "Index/document.iwa", "Index/./Document.iwa"] {
        let error = extract_pages_body(name, &archive, &mut Context::new(&mut cancel)).unwrap_err();
        assert_eq!(error.code, "UNSUPPORTED");
    }
}

#[test]
fn type_matches_do_not_replace_root_or_referenced_identity() {
    let mut archive = empty_member();
    record(&mut archive, Some(2), b"", &[(10_000, BODY_REF, b"")]);
    record(&mut archive, Some(42), b"", &[(2_001, BODY, b"")]);
    fails(&archive, "UNSUPPORTED");
    record(&mut archive, Some(1), b"", &[(1, BODY_REF, b"")]);
    fails(&archive, "UNSUPPORTED");

    for wrong_type in [0, 2_002, 2_005] {
        let mut archive = empty_member();
        record(&mut archive, Some(1), b"", &[(10_000, BODY_REF, b"")]);
        record(&mut archive, Some(42), b"", &[(wrong_type, BODY, b"")]);
        record(&mut archive, Some(99), b"", &[(2_001, BODY, b"")]);
        fails(&archive, "UNSUPPORTED");
    }
}

#[test]
fn missing_reference_empty_storage_and_empty_string_are_distinct() {
    assert!(extract(&member(b"\x7a\x02\x0a\x00", BODY)).unwrap().is_none());
    assert!(extract(&member(BODY_REF, b"\x08\x00")).unwrap().unwrap().is_empty());
    assert_eq!(extract(&member(BODY_REF, b"\x08\x00\x1a\x00")).unwrap(), Some(vec![""]));
    fails(&member(b"\x22\x02\x08\x43", BODY), "UNSUPPORTED");
    for storage in [b"\x1a\x03yes".as_slice(), b"\x08\x03\x1a\x03yes", b"\x08\x01", b"\x08\x07"] {
        fails(&member(BODY_REF, storage), "UNSUPPORTED");
    }
}

#[test]
fn settings_default_to_body_and_require_unambiguous_local_resolution() {
    for payload in [b"".as_slice(), b"\x08\x01", b"\x12\x02\x08\x00"] {
        let mut archive = member(BOTH_REFS, BODY);
        record(&mut archive, Some(7), b"", &[(10_012, payload, b"")]);
        assert_eq!(extract(&archive).unwrap(), Some(vec!["yes"]));
    }
    fails(&member(BOTH_REFS, BODY), "UNSUPPORTED");
    fails(&member(b"\x3a\x02\x08\x07", BODY), "UNSUPPORTED");
    for (type_id, payload, expected) in [
        (10_012, b"\x08\x00".as_slice(), "UNSUPPORTED"),
        (2_001, b"\x08\x01", "UNSUPPORTED"),
        (10_012, b"\x08\x00\x08\x01", "MALFORMED"),
        (10_012, b"\x0a\x00", "MALFORMED"),
    ] {
        let mut archive = member(BOTH_REFS, BODY);
        record(&mut archive, Some(7), b"", &[(type_id, payload, b"")]);
        fails(&archive, expected);
    }
    let mut archive = member(BOTH_REFS, BODY);
    record(&mut archive, Some(7), b"", &[(10_012, b"", b"")]);
    record(&mut archive, Some(7), b"", &[(10_012, b"\x08\x01", b"")]);
    fails(&archive, "MALFORMED");
    let mut archive = member(BOTH_REFS, BODY);
    record(&mut archive, Some(7), b"", &[(10_012, b"\x08\x01", b"\x38\x00")]);
    fails(&archive, "UNSUPPORTED");
    fails(&member(b"\x22\x02\x08\x2a\x3a\x02\x08\x07\x3a\x02\x08\x07", BODY), "MALFORMED");
}

#[test]
fn references_are_full_width_and_reject_external_or_conflicting_identity() {
    let mut archive = empty_member();
    let root = b"\x22\x0b\x08\xff\xff\xff\xff\xff\xff\xff\xff\xff\x01";
    record(&mut archive, Some(1), b"", &[(10_000, root, b"")]);
    record(&mut archive, Some(u64::MAX), b"", &[(2_001, BODY, b"")]);
    assert_eq!(extract(&archive).unwrap(), Some(vec!["yes"]));
    assert_eq!(extract(&member(b"\x22\x07\x08\x2a\x10\xd1\x0f\x18\x00", BODY)).unwrap(),
        Some(vec!["yes"]));

    for root in [
        b"\x22\x04\x08\x2a\x18\x01".as_slice(), // Explicit external, even with local ID 42.
        b"\x22\x05\x08\x2a\x10\xd5\x0f",       // Declared type 2005.
        b"\x22\x04\x08\x2a\x22\x00",           // Unrecognized reference field.
    ] {
        fails(&member(root, BODY), "UNSUPPORTED");
    }
    for root in [
        b"\x22\x00".as_slice(),
        b"\x22\x02\x08\x00",
        b"\x22\x04\x08\x07\x08\x2a",
        b"\x22\x02\x08\x2a\x22\x02\x08\x2a",
        b"\x20\x2a",
        b"\x22\x04\x08\x2a\x1a\x00",
    ] {
        fails(&member(root, BODY), "MALFORMED");
    }
}

#[test]
fn selected_full_record_checks_retained_envelopes() {
    let mut archive = member(BODY_REF, BODY);
    record(&mut archive, Some(1), b"", &[(2_001, BODY, b"")]);
    fails(&archive, "MALFORMED");
    let mut archive = member(BODY_REF, BODY);
    record(&mut archive, Some(42), b"", &[(0, b"", b"")]);
    fails(&archive, "MALFORMED");

    let mut archive = empty_member();
    record(&mut archive, Some(1), b"\x18\x00", &[(10_000, BODY_REF, b"\x12\x03\x01\x00\x05\x2a\x01\x2a")]);
    record(&mut archive, Some(42), b"\x18\x00", &[(2_001, BODY, b"")]);
    assert_eq!(extract(&archive).unwrap(), Some(vec!["yes"]));

    for extension in [b"\x18\x01".as_slice(), b"\x20\x00"] {
        let mut archive = empty_member();
        record(&mut archive, Some(1), b"", &[(10_000, BODY_REF, b"")]);
        record(&mut archive, Some(42), extension, &[(2_001, BODY, b"")]);
        fails(&archive, "UNSUPPORTED");
    }
    let mut archive = empty_member();
    record(&mut archive, Some(1), b"", &[(10_000, BODY_REF, b"")]);
    record(&mut archive, Some(42), b"", &[(2_001, BODY, b""), (2_001, BODY, b"")]);
    fails(&archive, "UNSUPPORTED");

    for extension in [b"\x38\x00".as_slice(), b"\x42\x00", b"\x4a\x00", b"\x52\x00", b"\x5a\x00", b"\x60\x00"] {
        let mut archive = empty_member();
        record(&mut archive, Some(1), b"", &[(10_000, BODY_REF, b"")]);
        record(&mut archive, Some(42), b"", &[(2_001, BODY, extension)]);
        fails(&archive, "UNSUPPORTED");
    }
    // The framer's projected ID/type/length would all match despite duplicates.
    for (header, info) in [
        (b"\x08\x2a".as_slice(), b"".as_slice()),
        (b"", b"\x08\xd1\x0f"),
        (b"", b"\x18\x07"),
    ] {
        let mut archive = empty_member();
        record(&mut archive, Some(1), b"", &[(10_000, BODY_REF, b"")]);
        record(&mut archive, Some(42), header, &[(2_001, BODY, info)]);
        fails(&archive, "MALFORMED");
    }
}

#[test]
fn validates_wire_shape_and_utf8_in_each_occurrence() {
    for storage in [
        b"\x08\x00\x08\x00\x1a\x03yes".as_slice(),
        b"\x0a\x00\x1a\x03yes",
        b"\x08\x00\x18\x00",
        b"\x08\x00\x1a\x02a",
        b"\x08\x00\x1a\x01\xff",
        b"\x08\x00\x1a\x01\xc3\x1a\x01\xa9",
    ] {
        fails(&member(BODY_REF, storage), "MALFORMED");
    }
}

#[test]
fn text_bytes_and_occurrences_have_independent_limits() {
    let mut storage = vec![0x08, 0x00];
    for byte in [b'a', b'b'] {
        storage.push(0x1a);
        push_varint(&mut storage, (TEXT / 2) as u64);
        storage.resize(storage.len() + TEXT / 2, byte);
    }
    let archive = member(BODY_REF, &storage);
    let text = extract(&archive).unwrap().unwrap();
    assert_eq!(text.iter().map(|field| field.len()).sum::<usize>(), TEXT);
    storage.extend_from_slice(b"\x1a\x01c");
    fails(&member(BODY_REF, &storage), "LIMIT");

    let mut empty_fields = vec![0x08, 0x00];
    for _ in 0..MAX_TEXT_FIELDS {
        empty_fields.extend_from_slice(b"\x1a\x00");
    }
    assert_eq!(extract(&member(BODY_REF, &empty_fields)).unwrap().unwrap().len(), MAX_TEXT_FIELDS);
    empty_fields.extend_from_slice(b"\x1a\x00");
    fails(&member(BODY_REF, &empty_fields), "LIMIT");

    let archive = member(BODY_REF, &empty_fields);
    let mut checks = 0;
    let mut cancel = || {
        checks += 1;
        checks == 128
    };
    let error = extract_pages_body(DOCUMENT_MEMBER, &archive, &mut Context::new(&mut cancel)).unwrap_err();
    assert_eq!(error.code, "CANCELLED");
}

fn empty_member() -> IwaArchive {
    IwaArchive { bytes: Vec::new(), objects: Vec::new() }
}

fn member(root: &[u8], storage: &[u8]) -> IwaArchive {
    let mut archive = empty_member();
    record(&mut archive, Some(1), b"", &[(10_000, root, b"")]);
    record(&mut archive, Some(42), b"", &[(2_001, storage, b"")]);
    archive
}

// Construct the framed representation directly for targeted semantic cases.
// The independent literal above exercises the actual framing entry point.
fn record(archive: &mut IwaArchive, id: Option<u64>, header_tail: &[u8], messages: &[(u32, &[u8], &[u8])]) {
    let bytes = &mut archive.bytes;
    let header_start = bytes.len();
    if let Some(id) = id {
        bytes.push(0x08);
        push_varint(bytes, id);
    }
    bytes.extend_from_slice(header_tail);
    let mut descriptors = Vec::new();
    for &(type_id, payload, info_tail) in messages {
        let mut info = vec![0x08];
        push_varint(&mut info, u64::from(type_id));
        info.push(0x18);
        push_varint(&mut info, payload.len() as u64);
        info.extend_from_slice(info_tail);
        bytes.push(0x12);
        push_varint(bytes, info.len() as u64);
        let start = bytes.len();
        bytes.extend_from_slice(&info);
        descriptors.push(IwaMessage { type_id, message_info: start..bytes.len(), payload: 0..0 });
    }
    let archive_info = header_start..bytes.len();
    for (descriptor, &(_, payload, _)) in descriptors.iter_mut().zip(messages) {
        let start = bytes.len();
        bytes.extend_from_slice(payload);
        descriptor.payload = start..bytes.len();
    }
    archive.objects.push(IwaObject { identifier: id, archive_info, messages: descriptors });
}

fn push_varint(bytes: &mut Vec<u8>, mut value: u64) {
    while value >= 128 {
        bytes.push((value as u8 & 0x7f) | 0x80);
        value >>= 7;
    }
    bytes.push(value as u8);
}

fn extract(archive: &IwaArchive) -> Result<Option<Vec<&str>>> {
    let mut cancel = || false;
    extract_pages_body("Index/Document.iwa", archive, &mut Context::new(&mut cancel))
}

fn fails(archive: &IwaArchive, code: &str) {
    assert_eq!(extract(archive).unwrap_err().code, code);
}
