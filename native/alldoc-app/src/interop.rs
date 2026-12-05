//! Client half of MarkdownEditAndroid.readResult / MarkdownEditWire.parseResult v1.
//! This decodes an already delivered activity result, not the editor's admission,
//! publication, provider, or ACK. No file access, grant, save or custody transition.
//! Missing or malformed delivery leaves the result UNKNOWN, even with resultCode 0.
//!
//! Android cutover boundary (app/src/main/AndroidManifest.xml): the pinned UI
//! libraries supply NativeActivity UI hosting and scene/widgets (core
//! crates/native-ui/src/android/{native_activity,launch}.rs; components
//! platform/android/NativeUi.kt). UI capability bits do not authorize IPC.
//! The following platform adapters must be dependency-owned:
//! - MarkdownEditResultActivity: explicit standard result launch, caller/initial
//!   caller, read permission, retained edit session and activity-result delivery.
//! - DocumentCapabilityActivity: four OACP actions, authenticated caller or user
//!   picker, consent, recipient-scoped broadcasts and activity results.
//! - CapabilityResultProvider (.oacp.results): non-exported grant-based outputs,
//!   read-only descriptors/metadata, request-bound edited.md and durable ACK.
//! - OriginalShareProvider (.originals): non-exported, read-only claimed originals.
//! - DocumentService (:documents): exported BIND_DOCUMENTS; descriptor custody,
//!   UID-bound AIDL sessions, callback death, cancellation and close.
//! - OacpProvider (oacp-sdk/src/main/AndroidManifest.xml): exported discovery
//!   at .oacp with URI grants disabled; distinct from the .oacp.results provider.
//! - Client adapters: lossless Bundle/ClipData + activity result callback, actual
//!   permission check, AIDL service/session/callback ABI and OACP delivery.
//! Keep all legacy endpoints until those adapters are proven; this module does
//! not register a component or grant read access.

pub const RESULT_EXTRA: &str = "app.smallthingz.alldoc.extra.MARKDOWN_EDIT_RESULT_V1";
const RESULT_PREFIX: &str = "content://app.smallthingz.alldoc.oacp.results/edit-results/";
const RESULT_LEAF: &str = "/edited.md";
const READ: u32 = 0x01;
const FORBIDDEN_GRANTS: u32 = 0x02 | 0x40 | 0x80; // write | persistable | prefix

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Newline { Lf, Crlf }

#[derive(Clone, Copy, PartialEq, Eq)]
pub struct Codec {
    pub bom: bool,
    pub newline: Newline,
}

/// Retained by the owner of this activity-result launch, from its *validated*
/// request; never reconstructed from delivered extras, the foreground editor or
/// the currently selected document. A pinned digest is mandatory for a receipt.
pub struct ExpectedEdit<'a> {
    pub request_id: &'a str,
    pub source_token: &'a str,
    pub input_sha256: &'a str,
    pub input_uri: &'a str,
    pub max_result_bytes: u32,
    pub codec: Codec,
    pub expected_result_sha256: Option<&'a str>,
}

/// Lossless Bundle primitive distinctions. Unsupported/null values must NOT
/// be omitted or coerced by the library-owned Android reader. Use Text for
/// well-formed Java strings, UnpairedUtf16 for strings with lone surrogates.
#[derive(Clone, Copy)]
pub enum Value<'a> {
    Int(i32), Long(i64), Boolean(bool), Text(&'a str), UnpairedUtf16(&'a [u16]),
    Bundle(&'a [Field<'a>]), Unsupported,
}
pub type Field<'a> = (&'a str, Value<'a>);

/// Classification of actual ClipData, not just its first URI. Only SingleUri
/// has exactly one item, with no text, HTML, Intent or (API 35+) IntentSender.
#[derive(Clone, Copy)]
pub enum Clip<'a> { Absent, SingleUri(&'a str), Other }

/// Facts captured together for this callback. The library must safely read the
/// actual nested RESULT_EXTRA Bundle (reject FDs in outer/inner/receipt Bundles
/// and unparcelling failures); unrelated outer extras need not be wire fields.
/// Result action/component/MIME are not admission checks in readResult.
pub struct ResultIntent<'a> {
    pub result_code: i32,
    pub flags: u32,
    pub data: Option<&'a str>,
    pub clip: Clip<'a>,
    pub fields: &'a [Field<'a>],
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResultError {
    MissingIntent, InvalidFields, Version, WrongOwner, InvalidPin, ForbiddenGrant,
    WrongCode, UnexpectedPayload, InvalidUri, InvalidClip, MissingRead, Digest,
    Codec, Size, Revision, InvalidReceipt, ReadCheck(ReadFailure),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ReadFailure { Interrupted, Unavailable }

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum FailureCode {
    UnsupportedInput, IncompatibleContract, SourceMismatch, PublicationFailed, AlreadyTransferred,
}
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Disposition { Retained, Discarded }
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Cleanup { Complete, Pending }
pub struct TransferReceipt<'a> {
    pub result_sha256: &'a str,
    pub disposition: Disposition,
    pub cleanup: Cleanup,
}

/// Never lossily convert an externally supplied Java error message to UTF-8.
pub enum FailureMessage<'a> { Text(&'a str), Utf16(&'a [u16]) }

/// For this retained launch only; keep the result paired with its original owner.
/// Validated metadata only. In particular, Edited is not proof the bytes have
/// been received or hashed. Deliberately no Debug on URIs, identities or messages.
pub enum EditOutcome<'a> {
    Edited { uri: &'a str, sha256: &'a str, bytes: u32, draft_revision: i64, codec: Codec },
    Cancelled,
    Failed { code: FailureCode, message: FailureMessage<'a>, receipt: Option<TransferReceipt<'a>> },
}

struct Fields<'a>(&'a [Field<'a>]);
impl<'a> Fields<'a> {
    fn at(&self, key: &str) -> Result<Value<'a>, ResultError> {
        self.0.iter().find(|(name, _)| *name == key).map(|(_, v)| *v)
            .ok_or(ResultError::InvalidFields)
    }
    fn text(&self, key: &str) -> Result<&'a str, ResultError> {
        match self.at(key)? {
            Value::Text(v) => Ok(v), _ => Err(ResultError::InvalidFields),
        }
    }
    fn long(&self, key: &str) -> Result<i64, ResultError> {
        match self.at(key)? {
            Value::Long(v) => Ok(v), _ => Err(ResultError::InvalidFields),
        }
    }
    // Each branch reads every distinct mandatory key. Exact cardinality then
    // excludes both extra fields and duplicate keys in non-Bundle adapters.
    fn len(&self, n: usize) -> Result<(), ResultError> {
        if self.0.len() == n { Ok(()) } else { Err(ResultError::InvalidFields) }
    }
}

fn hex(b: u8) -> bool { b.is_ascii_digit() || (b'a'..=b'f').contains(&b) }
fn sha(s: &str) -> bool { s.len() == 64 && s.bytes().all(hex) }
fn uuid(s: &str) -> bool {
    s.len() == 36 && s.bytes().enumerate().all(|(i, b)| {
        if matches!(i, 8 | 13 | 18 | 23) { b == b'-' } else { hex(b) }
    })
}

// Kotlin Char.isWhitespace = Character.isWhitespace || Character.isSpaceChar.
fn blank_char(c: char) -> bool {
    (c.is_whitespace() && c != '\u{85}') || ('\u{1c}'..='\u{1f}').contains(&c)
}

fn failure_message(value: Value<'_>) -> Result<FailureMessage<'_>, ResultError> {
    match value {
        Value::Text(s) if !s.contains('\0') && !s.chars().all(blank_char) => Ok(FailureMessage::Text(s)),
        // No whitespace predicate matches a surrogate (paired or unpaired).
        Value::UnpairedUtf16(s) if !s.contains(&0) && s.iter().any(|&u|
            !char::from_u32(u32::from(u)).is_some_and(blank_char)) => Ok(FailureMessage::Utf16(s)),
        _ => Err(ResultError::InvalidFields),
    }
}

fn terminal(intent: &ResultIntent<'_>, code: i32) -> Result<(), ResultError> {
    if intent.result_code != code { return Err(ResultError::WrongCode); }
    if intent.data.is_some() || !matches!(intent.clip, Clip::Absent) {
        return Err(ResultError::UnexpectedPayload);
    }
    Ok(())
}

/// The trusted dependency checks READ on the supplied URI for the receiver's own
/// PID and UID. Called once, only for a fully valid Edited result; no grant is requested.
pub fn read_edit_result<'a>(expected: &ExpectedEdit<'_>, intent: Option<ResultIntent<'a>>,
    check_receiver_read: impl FnOnce(&str) -> Result<bool, ReadFailure>)
    -> Result<EditOutcome<'a>, ResultError>
{
    let i = intent.ok_or(ResultError::MissingIntent)?;
    if i.flags & FORBIDDEN_GRANTS != 0 { return Err(ResultError::ForbiddenGrant); }
    let f = Fields(i.fields);
    if i.fields.len() > 11 { return Err(ResultError::InvalidFields); }
    if !matches!(f.at("version")?, Value::Int(1)) { return Err(ResultError::Version); }
    if !uuid(expected.request_id) || !uuid(expected.source_token) || !sha(expected.input_sha256)
        || f.text("requestId")? != expected.request_id || f.text("sourceToken")? != expected.source_token
        || f.text("inputSha256")? != expected.input_sha256 { return Err(ResultError::WrongOwner); }
    if expected.expected_result_sha256.is_some_and(|s| !sha(s)) { return Err(ResultError::InvalidPin); }

    match f.text("outcome")? {
        "Cancelled" => {
            f.len(5)?;
            terminal(&i, 0)?;
            Ok(EditOutcome::Cancelled)
        }
        "Edited" => {
            f.len(11)?;
            if i.result_code != -1 { return Err(ResultError::WrongCode); }
            let uri = i.data.ok_or(ResultError::InvalidUri)?;
            if uri.strip_prefix(RESULT_PREFIX).and_then(|s| s.strip_suffix(RESULT_LEAF))
                != Some(expected.request_id) || uri == expected.input_uri { return Err(ResultError::InvalidUri); }
            if !matches!(i.clip, Clip::SingleUri(s) if s == uri) { return Err(ResultError::InvalidClip); }
            if i.flags & READ == 0 { return Err(ResultError::MissingRead); }
            let digest = f.text("resultSha256")?;
            if !sha(digest) || expected.expected_result_sha256.is_some_and(|s| s != digest) {
                return Err(ResultError::Digest);
            }
            let codec = expected.codec;
            let newline = match codec.newline { Newline::Lf => "LF", Newline::Crlf => "CRLF" };
            if f.text("encoding")? != "UTF-8"
                || !matches!(f.at("bom")?, Value::Boolean(b) if b == codec.bom)
                || f.text("newline")? != newline {
                return Err(ResultError::Codec);
            }
            let bytes = u32::try_from(f.long("resultBytes")?).map_err(|_| ResultError::Size)?;
            if bytes > expected.max_result_bytes || bytes > 524_288 || (codec.bom && bytes < 3) {
                return Err(ResultError::Size);
            }
            let draft_revision = f.long("draftRevision")?;
            if draft_revision < 0 { return Err(ResultError::Revision); }
            if !check_receiver_read(uri).map_err(ResultError::ReadCheck)? { return Err(ResultError::MissingRead); }
            Ok(EditOutcome::Edited { uri, sha256: digest, bytes, draft_revision, codec })
        }
        "Error" => {
            terminal(&i, 1)?;
            let code = match f.text("code")? {
                "UNSUPPORTED_INPUT" => FailureCode::UnsupportedInput,
                "INCOMPATIBLE_CONTRACT" => FailureCode::IncompatibleContract,
                "SOURCE_MISMATCH" => FailureCode::SourceMismatch,
                "PUBLICATION_FAILED" => FailureCode::PublicationFailed,
                "ALREADY_TRANSFERRED" => FailureCode::AlreadyTransferred,
                _ => return Err(ResultError::InvalidFields),
            };
            let message = failure_message(f.at("message")?)?;
            let receipt = if code == FailureCode::AlreadyTransferred {
                f.len(8)?;
                let Value::Bundle(fields) = f.at("transferReceipt")? else { return Err(ResultError::InvalidReceipt); };
                let r = Fields(fields);
                r.len(3)?;
                let digest = r.text("resultSha256")?;
                if Some(digest) != expected.expected_result_sha256 { return Err(ResultError::InvalidReceipt); }
                let disposition = match r.text("disposition")? {
                    "retained" => Disposition::Retained, "discarded" => Disposition::Discarded,
                    _ => return Err(ResultError::InvalidReceipt),
                };
                let cleanup = match r.text("cleanup")? {
                    "complete" => Cleanup::Complete, "pending" => Cleanup::Pending,
                    _ => return Err(ResultError::InvalidReceipt),
                };
                Some(TransferReceipt { result_sha256: digest, disposition, cleanup })
            } else {
                f.len(7)?;
                None
            };
            Ok(EditOutcome::Failed { code, message, receipt })
        }
        _ => Err(ResultError::InvalidFields),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use Value::{Boolean, Int, Long, Text};

    const ID: &str = "7d4ab9cd-d9c3-4700-899f-9ce634e5bc02";
    const TOKEN: &str = "a2ca2ad2-ee44-4d16-a7ef-2ad876e43850";
    const INPUT: &str = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    const OUTPUT: &str = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    const URI: &str = "content://app.smallthingz.alldoc.oacp.results/edit-results/7d4ab9cd-d9c3-4700-899f-9ce634e5bc02/edited.md";
    fn request() -> ExpectedEdit<'static> {
        ExpectedEdit { request_id: ID, source_token: TOKEN, input_sha256: INPUT,
            input_uri: "content://example/input", max_result_bytes: 100,
            codec: Codec { bom: true, newline: Newline::Crlf }, expected_result_sha256: Some(OUTPUT) }
    }
    fn base<'a>(outcome: &'a str) -> Vec<Field<'a>> {
        vec![("version", Int(1)), ("requestId", Text(ID)), ("sourceToken", Text(TOKEN)),
             ("inputSha256", Text(INPUT)), ("outcome", Text(outcome))]
    }
    fn edited() -> Vec<Field<'static>> {
        let mut v = base("Edited");
        v.extend([("encoding", Text("UTF-8")), ("bom", Boolean(true)), ("newline", Text("CRLF")),
                  ("resultBytes", Long(3)), ("draftRevision", Long(0)), ("resultSha256", Text(OUTPUT))]);
        v
    }
    fn intent<'a>(fields: &'a [Field<'a>], code: i32) -> ResultIntent<'a> {
        ResultIntent { fields, result_code: code, flags: 0, data: None, clip: Clip::Absent }
    }
    fn returned<'a>(fields: &'a [Field<'a>]) -> ResultIntent<'a> {
        ResultIntent { flags: READ, data: Some(URI), clip: Clip::SingleUri(URI), ..intent(fields, -1) }
    }
    fn never(_: &str) -> Result<bool, ReadFailure> { panic!("unexpected permission lookup") }

    #[test]
    fn edited_checks_the_receiving_process_read_on_the_exact_uri() {
        let fields = edited();
        let read = |uri: &str| { assert_eq!(uri, URI); Ok(true) };
        assert!(matches!(read_edit_result(&request(), Some(returned(&fields)), read),
            Ok(EditOutcome::Edited { uri: URI, sha256: OUTPUT, bytes: 3, draft_revision: 0,
                                      codec: Codec { bom: true, newline: Newline::Crlf } })));
        assert!(matches!(read_edit_result(&request(), Some(returned(&fields)), |_| Ok(false)), Err(ResultError::MissingRead)));
        assert!(matches!(read_edit_result(&request(), Some(returned(&fields)), |_| Err(ReadFailure::Interrupted)),
            Err(ResultError::ReadCheck(ReadFailure::Interrupted))));
    }

    #[test]
    fn unpinned_first_delivery_allows_empty_utf8_without_bom() {
        let mut fields = edited();
        for (key, value) in [("resultBytes", Long(0)), ("bom", Boolean(false)), ("newline", Text("LF"))] {
            fields.iter_mut().find(|f| f.0 == key).unwrap().1 = value;
        }
        let expected = ExpectedEdit {
            expected_result_sha256: None,
            codec: Codec { bom: false, newline: Newline::Lf },
            ..request()
        };
        let i = ResultIntent { flags: READ | 0x1000_0000, ..returned(&fields) };
        assert!(matches!(read_edit_result(&expected, Some(i), |_| Ok(true)),
                         Ok(EditOutcome::Edited { bytes: 0, .. })));
    }

    #[test]
    fn wrong_uri_clip_or_flags_never_reach_permission_lookup() {
        let fields = edited();
        for uri in [URI.to_uppercase(), URI.replace("edited.md", "%65dited.md"),
                    URI.replace(ID, TOKEN), format!("{URI}?x"), format!("{URI}#x"),
                    URI.replace("content://", "file://"), URI.replace(".oacp.results", ".originals")] {
            let i = ResultIntent { data: Some(&uri), clip: Clip::SingleUri(&uri), ..returned(&fields) };
            assert!(matches!(read_edit_result(&request(), Some(i), never), Err(ResultError::InvalidUri)));
        }
        for clip in [Clip::Absent, Clip::Other, Clip::SingleUri("content://other/result")] {
            let i = ResultIntent { clip, ..returned(&fields) };
            assert!(matches!(read_edit_result(&request(), Some(i), never), Err(ResultError::InvalidClip)));
        }
        for flags in [0, READ | 2, READ | 64, READ | 128] {
            let i = ResultIntent { flags, ..returned(&fields) };
            assert!(read_edit_result(&request(), Some(i), never).is_err());
        }
        let same = ExpectedEdit { input_uri: URI, ..request() };
        assert!(matches!(read_edit_result(&same, Some(returned(&fields)), never), Err(ResultError::InvalidUri)));
    }

    #[test]
    fn edited_is_strict_about_request_identity_primitives_limits_and_codec() {
        for (key, value) in [("version", Long(1)), ("requestId", Text(TOKEN)), ("sourceToken", Text(ID)),
            ("inputSha256", Text(OUTPUT)), ("resultSha256", Text(INPUT)), ("resultBytes", Int(3)),
            ("resultBytes", Long(-1)), ("resultBytes", Long(2)), ("resultBytes", Long(101)),
            ("draftRevision", Long(-1)), ("encoding", Text("utf8")), ("bom", Boolean(false)),
            ("newline", Text("LF")), ("resultSha256", Value::Unsupported)] {
            let mut fields = edited();
            fields.iter_mut().find(|f| f.0 == key).unwrap().1 = value;
            assert!(read_edit_result(&request(), Some(returned(&fields)), never).is_err());
        }
        let mut duplicate = edited();
        duplicate[5] = duplicate[6];
        assert!(read_edit_result(&request(), Some(returned(&duplicate)), never).is_err());
    }

    #[test]
    fn explicit_owned_cancel_only_bare_malformed_or_payload_is_unknown() {
        let cancel = base("Cancelled");
        assert!(matches!(read_edit_result(&request(), Some(intent(&cancel, 0)), never), Ok(EditOutcome::Cancelled)));
        assert!(matches!(read_edit_result(&request(), None, never), Err(ResultError::MissingIntent)));
        for i in [intent(&[], 0), intent(&cancel, -1),
            ResultIntent { clip: Clip::Other, ..intent(&cancel, 0) },
            ResultIntent { data: Some(URI), ..intent(&cancel, 0) },
            ResultIntent { flags: 64, ..intent(&cancel, 0) }] {
            assert!(read_edit_result(&request(), Some(i), never).is_err());
        }
        assert!(matches!(read_edit_result(&request(), Some(ResultIntent { flags: READ, ..intent(&cancel, 0) }), never),
                         Ok(EditOutcome::Cancelled)));
        let mut extra = cancel;
        extra.push(("message", Text("no")));
        assert!(read_edit_result(&request(), Some(intent(&extra, 0)), never).is_err());
    }

    #[test]
    fn error_is_a_terminal_outcome_not_a_cancel_or_permission_receipt() {
        let mut fields = base("Error");
        fields.extend([("code", Text("PUBLICATION_FAILED")), ("message", Text("Draft retained."))]);
        assert!(matches!(read_edit_result(&request(), Some(intent(&fields, 1)), never),
            Ok(EditOutcome::Failed { code: FailureCode::PublicationFailed, receipt: None, .. })));
        fields.last_mut().unwrap().1 = Text(" \u{00a0}\u{001c}");
        assert!(read_edit_result(&request(), Some(intent(&fields, 1)), never).is_err());
    }

    #[test]
    fn error_preserves_java_utf16_code_units_even_for_a_lone_surrogate() {
        let original: &[u16] = &[0x0020, 0xd800];
        let mut fields = base("Error");
        fields.extend([("code", Text("UNSUPPORTED_INPUT")), ("message", Value::UnpairedUtf16(original))]);
        assert!(matches!(read_edit_result(&request(), Some(intent(&fields, 1)), never),
            Ok(EditOutcome::Failed { message: FailureMessage::Utf16(s), .. }) if s == original));
        fields.last_mut().unwrap().1 = Value::UnpairedUtf16(&[0xd800, 0]);
        assert!(read_edit_result(&request(), Some(intent(&fields, 1)), never).is_err());
    }

    #[test]
    fn already_transferred_requires_pinned_digest_and_exact_nested_receipt() {
        let receipt = [("resultSha256", Text(OUTPUT)), ("cleanup", Text("pending")), ("disposition", Text("discarded"))];
        let mut fields = base("Error");
        fields.extend([("code", Text("ALREADY_TRANSFERRED")), ("message", Text("Previously returned.")),
                       ("transferReceipt", Value::Bundle(&receipt))]);
        assert!(matches!(read_edit_result(&request(), Some(intent(&fields, 1)), never),
            Ok(EditOutcome::Failed { code: FailureCode::AlreadyTransferred,
                receipt: Some(TransferReceipt { cleanup: Cleanup::Pending, disposition: Disposition::Discarded, .. }), .. })));
        for pin in [None, Some(INPUT), Some("BAD")] {
            let expected = ExpectedEdit { expected_result_sha256: pin, ..request() };
            assert!(read_edit_result(&expected, Some(intent(&fields, 1)), never).is_err());
        }
        fields.last_mut().unwrap().1 = Value::Bundle(&receipt[..2]);
        assert!(read_edit_result(&request(), Some(intent(&fields, 1)), never).is_err());
    }
}
