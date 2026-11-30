fn frame(output: &mut impl Write, kind: u32, id: u32, metadata: Value, image: &[u8]) -> Result<(), String> {
    let json = serde_json::to_vec(&metadata).map_err(super::fail)?;
    if json.len() > JSON_LIMIT || image.len() > super::OUTPUT_LIMIT { return Err("Worksheet response exceeds reader budget".into()); }
    output.write_all(b"ZSG1").map_err(super::fail)?;
    for value in [kind, id, json.len() as u32, image.len() as u32] { output.write_all(&value.to_le_bytes()).map_err(super::fail)?; }
    output.write_all(&json).map_err(super::fail)?;
    output.write_all(image).map_err(super::fail)?;
    output.flush().map_err(super::fail)
}

fn command(input: &mut impl BufRead) -> Result<Option<Value>, String> {
    let mut bytes = Vec::with_capacity(256);
    loop {
        let available = input.fill_buf().map_err(super::fail)?;
        if available.is_empty() {
            return if bytes.is_empty() { Ok(None) } else { Err("Incomplete worksheet command".into()) };
        }
        let count = available.iter().position(|v| *v == b'\n').map_or(available.len(), |i| i + 1);
        if bytes.len() + count > COMMAND_LIMIT { return Err("Worksheet command exceeds reader budget".into()); }
        let end = available[count - 1] == b'\n';
        bytes.extend_from_slice(&available[..count]);
        input.consume(count);
        if end { return serde_json::from_slice(&bytes).map(Some).map_err(|_| "Invalid worksheet command".into()); }
    }
}

fn raster_capabilities(mut info: Value) -> Value {
    info["rasterEncodings"] = json!(["png", RAW_RASTER_ENCODING]);
    info
}

fn parse_raster_encoding(value: Option<&Value>) -> Result<bool, String> {
    match value {
        None => Ok(false),
        Some(Value::String(value)) if value == "png" => Ok(false),
        Some(Value::String(value)) if value == RAW_RASTER_ENCODING => Ok(true),
        _ => Err("Unsupported worksheet raster encoding".into()),
    }
}

