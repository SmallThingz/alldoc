use super::*;
use std::cell::Cell;

// Synthetic framing vectors use the public TSP envelope tags only. Their type
// IDs and payload bytes make no assertion about any Pages/Numbers/Keynote type.
fn varint(mut value: u64) -> Vec<u8> {
    let mut bytes = Vec::new();
    while value >= 128 {
        bytes.push((value as u8 & 0x7f) | 0x80);
        value >>= 7;
    }
    bytes.push(value as u8);
    bytes
}

fn literal_block(bytes: &[u8]) -> Vec<u8> {
    let mut encoded = varint(bytes.len() as u64);
    if bytes.is_empty() { return encoded; }
    let last = u32::try_from(bytes.len() - 1).unwrap();
    if bytes.len() <= 60 {
        encoded.push((last << 2) as u8);
    } else {
        let count = if last <= 0xff { 1 } else if last <= 0xffff { 2 }
            else if last <= 0xffffff { 3 } else { 4 };
        encoded.push(((59 + count) << 2) as u8);
        encoded.extend_from_slice(&last.to_le_bytes()[..count]);
    }
    encoded.extend_from_slice(bytes);
    encoded
}

fn frame(block: &[u8]) -> Vec<u8> {
    let length = u32::try_from(block.len()).unwrap();
    assert!(length <= 0xffffff);
    let mut bytes = vec![0];
    bytes.extend_from_slice(&length.to_le_bytes()[..3]);
    bytes.extend_from_slice(block);
    bytes
}

fn envelope(header: &[u8], payload: &[u8]) -> Vec<u8> {
    let mut bytes = varint(header.len() as u64);
    bytes.extend_from_slice(header);
    bytes.extend_from_slice(payload);
    bytes
}

fn record(identifier: Option<u64>, messages: &[(u32, &[u8])]) -> Vec<u8> {
    let mut header = Vec::new();
    let mut payload = Vec::new();
    if let Some(identifier) = identifier {
        header.push(0x08);
        header.extend(varint(identifier));
    }
    for (kind, bytes) in messages {
        let mut info = vec![0x08];
        info.extend(varint(u64::from(*kind)));
        info.push(0x18);
        info.extend(varint(bytes.len() as u64));
        header.push(0x12);
        header.extend(varint(info.len() as u64));
        header.extend(info);
        payload.extend_from_slice(bytes);
    }
    envelope(&header, &payload)
}

fn decode(input: &[u8]) -> Result<IwaArchive> {
    let mut cancel = || false;
    decode_iwa(input, &mut Context::new(&mut cancel))
}

fn error(input: &[u8], expected: &str) {
    assert_eq!(decode(input).unwrap_err().code, expected);
}

fn raw_output(input: &[u8]) -> Result<Vec<u8>> {
    let mut cancel = || false;
    let mut output = Vec::new();
    inflate_snappy(input, &mut output, &mut Context::new(&mut cancel))?;
    Ok(output)
}

#[test]
fn records_cross_compression_chunks_and_preserve_opaque_text_and_binary_bytes() {
    let text = "A\u{0301} 👩‍💻 שלום\0".as_bytes();
    let binary = &[0xff, 0, 0x80, 0x01];
    let mut raw = record(Some(u64::MAX), &[(7, text), (42, binary)]);
    raw.extend(record(None, &[(0, b"tail")]));
    // Three-byte blocks split the object length, ArchiveInfo, MessageInfo and
    // UTF-8 code units. The decoded record stream is independent of those cuts.
    let input: Vec<u8> = raw.chunks(3).flat_map(|part| frame(&literal_block(part))).collect();
    let decoded = decode(&input).unwrap();
    assert_eq!(decoded.bytes, raw);
    assert_eq!(decoded.objects.len(), 2);
    let first = &decoded.objects[0];
    assert_eq!(first.identifier, Some(u64::MAX));
    assert_eq!(first.messages.len(), 2);
    assert_eq!(first.messages[0].type_id, 7);
    assert_eq!(&decoded.bytes[first.messages[0].payload.clone()], text);
    assert_eq!(&decoded.bytes[first.messages[1].payload.clone()], binary);
    assert_eq!(&decoded.bytes[first.messages[0].message_info.clone()], &[8, 7, 24, text.len() as u8]);
    assert_eq!(decoded.objects[1].identifier, None);
    assert_eq!(decoded.objects[1].messages[0].type_id, 0);
    assert_eq!(&decoded.bytes[decoded.objects[1].messages[0].payload.clone()], b"tail");
    assert!(first.archive_info.end <= first.messages[0].payload.start);
}

#[test]
fn fixed_snappy_copy_vectors_include_overlap_and_every_copy_encoding() {
    // One literal x followed by offset-one copies of four or eight bytes.
    for (block, expected) in [
        (&[5, 0, b'x', 1, 1][..], b"xxxxx".as_slice()),
        (&[9, 0, b'x', 0x1e, 1, 0][..], b"xxxxxxxxx".as_slice()),
        (&[9, 0, b'x', 0x1f, 1, 0, 0, 0][..], b"xxxxxxxxx".as_slice()),
    ] {
        assert_eq!(raw_output(block).unwrap(), expected);
    }
}

#[test]
fn long_literals_and_high_copy_offset_bits_are_not_truncated() {
    let prefix: Vec<u8> = (0..=255).chain(std::iter::once(0)).collect();
    let mut block = varint(261);
    block.extend_from_slice(&[0xf4, 0, 1]); // Literal length 257.
    block.extend_from_slice(&prefix);
    block.extend_from_slice(&[0x21, 1]); // Copy four bytes from offset 257.
    let mut expected = prefix;
    expected.extend_from_slice(&[0, 1, 2, 3]);
    assert_eq!(raw_output(&block).unwrap(), expected);
    for length in [60, 61, 256, 257, 65_537] {
        let data = vec![0x83; length];
        assert_eq!(raw_output(&literal_block(&data)).unwrap(), data);
    }
    let mut block = varint(65_541);
    block.extend_from_slice(&[0xf8, 0, 0, 1]); // Literal length 65537.
    let mut expected = vec![b'Z'; 65_537];
    expected[..4].copy_from_slice(b"ABCD");
    block.extend_from_slice(&expected);
    block.extend_from_slice(&[0x0f, 1, 0, 1, 0]); // Copy four from offset 65537.
    expected.extend_from_slice(b"ABCD");
    assert_eq!(raw_output(&block).unwrap(), expected);
}

#[test]
fn a_copy_cannot_borrow_history_from_an_earlier_iwa_chunk() {
    let mut input = frame(&[1, 0, b'x']);
    input.extend(frame(&[4, 1, 1]));
    error(&input, "MALFORMED");
}

#[test]
fn malformed_snappy_lengths_literals_offsets_and_trailing_data_are_errors() {
    for block in [
        &[0x80][..],
        &[1, 0][..],
        &[4, 1, 0][..],
        &[4, 1, 1][..],
        &[5, 12, b'a', b'b', b'c', b'd'][..],
        &[1, 0, b'x', 0x1e, 1, 0][..],
        &[1, 0xfc, 0xff, 0xff, 0xff, 0xff][..],
        &[0, 0, b'x'][..],
        &[0x80, 0x80, 0x80, 0x80, 0x80, 0][..],
    ] {
        assert_eq!(raw_output(block).unwrap_err().code, "MALFORMED");
    }
}

#[test]
fn truncated_and_unsupported_chunk_headers_return_ordinary_errors() {
    for input in [&[0][..], &[0, 1, 0][..], &[0, 2, 0, 0, 0][..]] {
        error(input, "MALFORMED");
    }
    error(&[1, 0, 0, 0], "UNSUPPORTED");
    error(&[0xff, 0, 0, 0], "UNSUPPORTED");
}

#[test]
fn required_zero_values_are_present_and_identifier_absence_is_preserved() {
    let raw = envelope(&[0x12, 4, 8, 0, 24, 0], &[]);
    let decoded = decode(&frame(&literal_block(&raw))).unwrap();
    assert_eq!(decoded.objects[0].identifier, None);
    assert_eq!(decoded.objects[0].messages[0].type_id, 0);
    assert!(decoded.objects[0].messages[0].payload.is_empty());
    let decoded = decode(&frame(&literal_block(&record(Some(0), &[])))).unwrap();
    assert_eq!(decoded.objects[0].identifier, Some(0));
}

#[test]
fn duplicate_scalars_use_the_last_value_and_repeated_messages_keep_wire_order() {
    let header = [8, 1, 8, 2,
        0x12, 8, 8, 99, 8, 0, 24, 5, 24, 0,
        0x12, 4, 8, 7, 24, 1];
    let decoded = decode(&frame(&literal_block(&envelope(&header, b"q")))).unwrap();
    let object = &decoded.objects[0];
    assert_eq!(object.identifier, Some(2));
    assert_eq!(object.messages.iter().map(|m| m.type_id).collect::<Vec<_>>(), vec![0, 7]);
    assert!(object.messages[0].payload.is_empty());
    assert_eq!(&decoded.bytes[object.messages[1].payload.clone()], b"q");
}

#[test]
fn unknown_scalar_fixed_and_length_fields_stay_in_the_retained_header() {
    let header = [0x20, 0x96, 1,
        0x29, 0, 0, 0, 0, 0, 0, 0, 0,
        0x32, 3, b'a', b'b', b'c',
        0x3d, 0, 0, 0, 0, 8, 0];
    let decoded = decode(&frame(&literal_block(&envelope(&header, &[])))).unwrap();
    assert_eq!(decoded.objects[0].identifier, Some(0));
    assert_eq!(&decoded.bytes[decoded.objects[0].archive_info.clone()], &header);
    error(&frame(&literal_block(&envelope(&[0x1b, 0x1c], &[]))), "UNSUPPORTED");
}

#[test]
fn missing_required_fields_invalid_tags_and_truncated_payloads_are_errors() {
    for raw in [
        &[1, 0][..],
        &[1, 0x0e][..],
        &[1, 0x12][..],
        &[4, 0x12, 2, 8, 0][..],
        &[4, 0x12, 2, 24, 0][..],
        &[6, 0x12, 4, 8, 1, 24, 1][..],
        &[0x80][..],
        &[0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 2][..],
    ] {
        error(&frame(&literal_block(raw)), "MALFORMED");
    }
    for field in [8, 24] {
        let mut info = vec![field];
        info.extend(varint(u64::from(u32::MAX) + 1));
        let mut header = vec![0x12];
        header.extend(varint(info.len() as u64));
        header.extend(info);
        error(&frame(&literal_block(&envelope(&header, &[]))), "MALFORMED");
    }
}

#[test]
fn cumulative_output_and_metadata_counts_share_bounded_error_contracts() {
    let mut cancel = || false;
    let mut cx = Context::new(&mut cancel);
    cx.inflate(MAX_EXPANDED - 1).unwrap();
    assert_eq!(decode_iwa(&frame(&literal_block(&[0, 0])), &mut cx).unwrap_err().code, "LIMIT");
    assert_eq!(raw_output(&varint((MAX_EXPANDED + 1) as u64)).unwrap_err().code, "LIMIT");
    error(&frame(&literal_block(&varint((MAX_HEADER_BYTES + 1) as u64))), "LIMIT");
    error(&frame(&literal_block(&vec![0; MAX_OBJECTS + 1])), "LIMIT");
    error(&frame(&[0]).repeat(MAX_CHUNKS + 1), "LIMIT");
    let messages = vec![(0, b"".as_slice()); MAX_MESSAGES + 1];
    error(&frame(&literal_block(&record(None, &messages))), "LIMIT");
    error(&vec![0; INPUT + 1], "LIMIT");
}

#[test]
fn cancellation_is_observed_before_work_and_inside_long_literal_and_record_walks() {
    let mut stopped = || true;
    assert_eq!(decode_iwa(&[], &mut Context::new(&mut stopped)).unwrap_err().code, "CANCELLED");
    for raw in [vec![0; 16_384], vec![0; 128]] {
        let calls = Cell::new(0);
        let mut stop_later = || {
            calls.set(calls.get() + 1);
            calls.get() >= 7
        };
        let result = decode_iwa(&frame(&literal_block(&raw)), &mut Context::new(&mut stop_later));
        assert_eq!(result.unwrap_err().code, "CANCELLED");
    }
}

#[test]
fn empty_stream_and_empty_object_have_distinct_successful_shapes() {
    assert!(decode(&[]).unwrap().objects.is_empty());
    let decoded = decode(&frame(&literal_block(&[0]))).unwrap();
    assert_eq!(decoded.objects.len(), 1);
    assert_eq!(decoded.objects[0].identifier, None);
    assert!(decoded.objects[0].messages.is_empty());
}
