# AllDoc initial authored PDF continuity checkpoint

Keep a retained authored PDF page's appearance stable across automatic zoom
refinement for the same page and requested palette/roughness. Preserve the
existing positive-to-fallback guard. A qualified explicit Retry allows one
recovery attempt; cancellation or fallback cannot authorize a later zoom flip.

Three production and two existing test files are adopted from independently
reviewed exact source. Seven new host and six model cases are uncompiled/unrun
at publication; the existing seven host cases remain unchanged. Source checks
passed. This is not native, runtime, performance, or release qualification.
Protected files, ledger, real HEAD/index, and artifacts remain unchanged.
