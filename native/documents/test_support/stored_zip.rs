pub(crate) fn stored_test_package(parts: &[(&str, &str)]) -> Vec<u8> {
    let (mut zip, mut central) = (Vec::new(), Vec::new());
    for &(name, body) in parts {
        let offset = (zip.len() as u32).to_le_bytes();
        let size = (body.len() as u32).to_le_bytes();
        let mut local = [0; 30];
        local[..4].copy_from_slice(b"PK\x03\x04");
        local[4..6].copy_from_slice(&20u16.to_le_bytes());
        local[12..14].copy_from_slice(&33u16.to_le_bytes()); // 1980-01-01
        local[14..18].copy_from_slice(&crc32fast::hash(body.as_bytes()).to_le_bytes());
        local[18..22].copy_from_slice(&size);
        local[22..26].copy_from_slice(&size);
        local[26..28].copy_from_slice(&(name.len() as u16).to_le_bytes());
        zip.extend_from_slice(&local);
        zip.extend_from_slice(name.as_bytes());
        zip.extend_from_slice(body.as_bytes());

        let mut entry = [0; 46];
        entry[..4].copy_from_slice(b"PK\x01\x02");
        entry[4..6].copy_from_slice(&20u16.to_le_bytes());
        entry[6..32].copy_from_slice(&local[4..30]);
        entry[42..46].copy_from_slice(&offset);
        central.extend_from_slice(&entry);
        central.extend_from_slice(name.as_bytes());
    }
    let mut end = [0; 22];
    let count = (parts.len() as u16).to_le_bytes();
    end[..4].copy_from_slice(b"PK\x05\x06");
    end[8..10].copy_from_slice(&count);
    end[10..12].copy_from_slice(&count);
    end[12..16].copy_from_slice(&(central.len() as u32).to_le_bytes());
    end[16..20].copy_from_slice(&(zip.len() as u32).to_le_bytes());
    zip.extend_from_slice(&central);
    zip.extend_from_slice(&end);
    zip
}
