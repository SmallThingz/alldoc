use std::io::{Cursor, Read, Write};
use zip::write::SimpleFileOptions;

pub(crate) fn rewrite_parts(base: &[u8], mut edit: impl FnMut(&str, Vec<u8>) -> Vec<u8>) -> Vec<u8> {
    let mut source = zip::ZipArchive::new(Cursor::new(base)).unwrap();
    let mut output = zip::ZipWriter::new(Cursor::new(Vec::new()));
    let options = SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
    for i in 0..source.len() {
        let mut part = source.by_index(i).unwrap();
        let name = part.name().unwrap().into_owned();
        let mut data = Vec::new();
        part.read_to_end(&mut data).unwrap();
        output.start_file(&name, options).unwrap();
        output.write_all(&edit(&name, data)).unwrap();
    }
    output.finish().unwrap().into_inner()
}

pub(crate) fn word_fixture(properties: &str, background: &str) -> Vec<u8> {
    let properties = if properties.contains("<w:color") { properties.to_owned() }
        else { format!(r#"<w:color w:val="000000"/>{properties}"#) };
    let body = format!(r#"<?xml version="1.0" encoding="UTF-8"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
 xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
 xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
 xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">
{background}<w:body><w:p><w:pPr><w:spacing w:before="0" w:after="0"/></w:pPr>
<w:r><w:rPr><w:rFonts w:ascii="Source Sans 3" w:hAnsi="Source Sans 3"/>
<w:sz w:val="60"/>{properties}</w:rPr>
<w:t>MMMM semantic ink across tile boundaries</w:t></w:r></w:p>
<w:sectPr><w:pgSz w:w="12240" w:h="15840"/>
<w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr>
</w:body></w:document>"#);
    rewrite_parts(include_bytes!("../../../../../app/src/androidTest/assets/office/sample.docx"), |name, data| {
        if name == "word/document.xml" { body.as_bytes().to_vec() } else { data }
    })
}
