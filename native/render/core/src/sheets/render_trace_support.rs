// Test-only coarse attribution: no I/O or allocation inside the timed render.
type RenderStages = [Option<Duration>; 7];
std::thread_local! {
    static RENDER_STAGES: std::cell::Cell<Option<RenderStages>> = const { std::cell::Cell::new(None) };
}

pub(super) fn record_render_stage(index: usize, start: Instant) {
    RENDER_STAGES.with(|slot| {
        if let Some(mut stages) = slot.get() {
            stages[index] = Some(start.elapsed());
            slot.set(Some(stages));
        }
    });
}

struct RenderStageTrace(Option<RenderStages>);
impl RenderStageTrace {
    fn begin() -> Self { Self(RENDER_STAGES.with(|slot| slot.replace(Some([None; 7])))) }
    fn finish(self) -> RenderStages { RENDER_STAGES.with(|slot| slot.get().expect("active render trace")) }
}
impl Drop for RenderStageTrace {
    fn drop(&mut self) { RENDER_STAGES.with(|slot| slot.set(self.0)); }
}

