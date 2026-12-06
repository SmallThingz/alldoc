//! AllDoc's NativeActivity entry and navigation for the mounted Rust scenes.
pub mod appearance;
pub mod document;
pub mod drafts;
#[cfg(all(target_os = "android", feature = "external-document-picker"))]
mod external_picker;
pub mod formats;
pub mod interop;
pub mod library;
pub mod platform_contract;
pub mod reader;
pub mod reading_scene;
pub mod selection;
pub mod worksheet;

#[path = "../../render/core/src/reader_limits.rs"]
mod reader_limits;

use library::{Home, HomeEffect, Load, Scene};
use platform_contract::ContentUri;
use native_ui::{
    IRect,
    app::{AppChanges, AppEvent, AppHost, Frame, WindowConfiguration, WindowMetrics},
    dsl::{ActionId, Node},
    ui,
};
use smallthingz_native_ui::alldoc::ReaderPalette;

// Home allocates in 0x4000_0000..0x8000_0000. Reader owns 0x2500 and 0x2501.
const BACK_TO_HOME: ActionId = ActionId(0xff00_0001);

enum Route {
    Unmounted,
    Home(Scene),
    Reader(reading_scene::Reader),
    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    External(external_picker::Flow),
    #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
    Pdf(external_picker::Page),
    NeedsHost(HomeEffect),
}

struct Shell {
    #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
    zoom_gate: std::rc::Rc<external_picker::zoom_mount::Gate>,
    home: Home,
    route: Route,
    metrics: WindowMetrics,
    configuration: Option<WindowConfiguration>,
}

impl Default for Shell {
    fn default() -> Self {
        Self {
            #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
            zoom_gate: Default::default(),
            home: Home::session(cfg!(all(target_os = "android", feature = "external-document-picker"))),
            route: Route::Unmounted,
            metrics: WindowMetrics::new(0, 0),
            configuration: None,
        }
    }
}

// Before the first resource sample (or after withdrawal), use unit scale.
// Resizing a window is not a density change.
fn density(config: Option<WindowConfiguration>) -> f32 {
    config.map_or(1.0, WindowConfiguration::density)
}

fn font_scale(config: Option<WindowConfiguration>) -> f32 {
    config.map_or(1.0, WindowConfiguration::font_scale)
}

#[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
fn zoom_scales(config: Option<WindowConfiguration>) -> Option<(f32, f32)> {
    config.map(|c| (c.density(), c.font_scale()))
}

#[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
fn update_zoom_controls(previous: Option<WindowConfiguration>, next: Option<WindowConfiguration>,
    geometry: impl FnOnce(Option<(f32, f32)>),
) -> AppChanges {
    let scales = zoom_scales(next);
    if zoom_scales(previous) == scales { return AppChanges::NONE; }
    // No sample means no zoom controls, even when the ordinary page still fits at unit scale.
    geometry(scales);
    AppChanges::ALL
}

impl Shell {
    fn show_home(&mut self) {
        let size = self.metrics;
        self.route = Route::Home(self.home.window_scene(size.width, size.height, density(self.configuration),
            font_scale(self.configuration), &[]));
    }

    #[cfg(any(test, not(all(target_os = "android", feature = "external-document-picker"))))]
    fn update(&mut self, event: AppEvent) -> AppChanges {
        self.reduce(event, |_| None)
    }

    #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
    fn pdf_viewport(&mut self, size: WindowMetrics) {
        if let Route::External(flow) = &mut self.route {
            let bounds = size.bounds();
            #[cfg(feature = "external-pdf-zoom")]
            flow.zoom_geometry(bounds, zoom_scales(self.configuration));
            flow.viewport(bounds.right, bounds.bottom, density(self.configuration));
        }
    }

    fn reduce(&mut self, event: AppEvent, open_picker: impl FnOnce(Option<ContentUri>) -> Option<Route>) -> AppChanges {
        match event {
            AppEvent::Opened(size) | AppEvent::Resized(size) => {
                if (size.width, size.height) != (self.metrics.width, self.metrics.height) {
                    if let Route::Reader(reader) = &mut self.route { reader.invalidate_grid_layout(); }
                    #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                    self.pdf_viewport(size);
                }
                self.metrics = size;
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                if let Route::External(flow) = &self.route && let Some(failure) = flow.failure() {
                    failure.remeasure(size.bounds(), density(self.configuration), font_scale(self.configuration));
                }
                if matches!(self.route, Route::Home(_) | Route::Unmounted) {
                    self.show_home();
                }
            }
            AppEvent::WindowConfiguration(next) => {
                if self.configuration == next { return AppChanges::NONE; }
                let previous = self.configuration;
                self.configuration = next;
                let resized = density(previous) != density(next);
                let font_changed = font_scale(previous) != font_scale(next);
                // Terminal failures are not a reader viewport, with or without
                // the zoom feature. Retire hidden offers before the next draw.
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                if let Route::External(flow) = &self.route && let Some(failure) = flow.failure() {
                    failure.remeasure(self.metrics.bounds(), density(next), font_scale(next));
                    return if resized || font_changed { AppChanges::ALL } else { AppChanges::NONE };
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
                if !resized && let Route::External(flow) = &mut self.route {
                    let bounds = self.metrics.bounds();
                    return update_zoom_controls(previous, next, |scales| flow.zoom_geometry(bounds, scales));
                }
                let home_row = |sample| self.home.row_height(self.metrics.height, density(sample), font_scale(sample));
                let reflow = font_changed && (matches!(&self.route, Route::Reader(r) if r.uses_text_slices())
                    || (matches!(self.route, Route::Home(_)) && !resized && home_row(previous) != home_row(next)));
                #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                let reflow = reflow || (font_changed && matches!(&self.route,
                    Route::External(flow) if flow.pdf_failure_visible()));
                if (!resized && !reflow) || matches!(self.route, Route::Unmounted) {
                    return AppChanges::NONE;
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                if resized { self.pdf_viewport(self.metrics); }
                if let Route::Reader(reader) = &mut self.route { reader.invalidate_grid_layout(); }
                if matches!(self.route, Route::Home(_)) { self.show_home(); }
            }
            AppEvent::Action(action) => match &mut self.route {
                Route::Home(scene) => match self.home.activate(scene, action) {
                    Some(HomeEffect::OpenOfficeGuideExample) => {
                        self.route = Route::Reader(reading_scene::Reader::open_example());
                    }
                    Some(HomeEffect::Refresh(request)) => {
                        self.home.finish_refresh(request, Load::Unavailable);
                        self.show_home();
                    }
                    Some(effect @ (HomeEffect::OpenPicker | HomeEffect::RepickRecent(_))) => {
                        let expected = match &effect {
                            HomeEffect::RepickRecent(target) => Some(target.uri().clone()),
                            _ => None,
                        };
                        self.route = open_picker(expected).unwrap_or(Route::NeedsHost(effect));
                    }
                    Some(effect) => self.route = Route::NeedsHost(effect),
                    None if self.home.owns(scene) => return AppChanges::NONE,
                    None => self.show_home(),
                },
                Route::Reader(_) | Route::NeedsHost(_) if action == BACK_TO_HOME => {
                    self.show_home();
                }
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                Route::External(_) if action == BACK_TO_HOME => self.show_home(),
                #[cfg(all(target_os = "android", feature = "external-document-picker"))]
                Route::External(flow) if flow.failure().is_some_and(|f| f.chooses(action)) => {
                    // A new foreground selection, even if the failed open began from Recents.
                    self.route = open_picker(None).unwrap_or(Route::NeedsHost(HomeEffect::OpenPicker));
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-page"))]
                Route::External(flow) => {
                    if !flow.navigate(action) { return AppChanges::NONE; }
                }
                #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
                Route::Pdf(_) if action == BACK_TO_HOME => self.show_home(),
                Route::Reader(reader) => {
                    if !reader.activate(action) {
                        return AppChanges::NONE;
                    }
                }
                _ => return AppChanges::NONE,
            },
            AppEvent::Closed => {
                self.home.clear_session_recents();
                self.configuration = None;
                self.route = Route::Unmounted;
                return AppChanges::NONE;
            }
            _ => return AppChanges::NONE,
        }
        AppChanges::ALL
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn ready(&mut self) -> AppChanges {
        use external_picker::Progress;
        let (progress, success) = {
            let Route::External(flow) = &mut self.route else { return AppChanges::NONE };
            #[cfg(feature = "external-pdf-page")]
            let progress = {
                let bounds = self.metrics.bounds();
                #[cfg(feature = "external-pdf-zoom")]
                flow.zoom_geometry(bounds, zoom_scales(self.configuration));
                flow.ready_at(bounds.right, bounds.bottom, density(self.configuration))
            };
            #[cfg(not(feature = "external-pdf-page"))]
            let progress = flow.ready();
            (progress, flow.take_recent_success())
        };
        if let Some(success) = success {
            self.remember_external(success);
        }
        match progress {
            Progress::None => AppChanges::NONE,
            Progress::Changed => AppChanges::ALL,
            #[cfg(all(feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Progress::Pdf(page) => {
                self.route = Route::Pdf(page);
                AppChanges::ALL
            }
            Progress::Open(reader) => {
                self.route = Route::Reader(reader);
                AppChanges::ALL
            }
        }
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn remember_external(&mut self, success: external_picker::RecentSuccess) {
        // The current Flow already validated the originating ticket; never store it.
        let external_picker::RecentSuccess { ticket: _origin, uri, display_name, kind } = success;
        let fallback = match kind {
            external_picker::RecentKind::SemanticReader => "Unnamed document",
            external_picker::RecentKind::OriginalPdfPage => "Unnamed PDF document",
        };
        self.home.record_session_open(uri, display_name, fallback);
    }

    fn with_node<R>(
        &self,
        reader_palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> Option<R> {
        let bounds = self.metrics.bounds();
        let (message, submit) = match &self.route {
            Route::Unmounted => return None,
            Route::Home(scene) => return Some(scene.with_node(submit)),
            Route::Reader(reader) => {
                return Some(reader.with_node(bounds.right, bounds.bottom, self.configuration, BACK_TO_HOME, reader_palette, submit));
            }
            #[cfg(all(target_os = "android", feature = "external-document-picker"))]
            Route::External(flow) => {
                #[cfg(feature = "external-pdf-page")]
                let submit = match flow.with_pdf(
                    BACK_TO_HOME, bounds, density(self.configuration), font_scale(self.configuration), submit,
                ) {
                    Ok(result) => return Some(result),
                    Err(submit) => submit,
                };
                if let Some(failure) = flow.failure() {
                    return Some(failure.preview(
                        bounds, density(self.configuration), font_scale(self.configuration), BACK_TO_HOME, submit,
                    ));
                }
                (flow.message(), submit)
            }
            #[cfg(all(target_os = "android", feature = "external-pdf-reader", not(feature = "external-pdf-page")))]
            Route::Pdf(page) => {
                return Some(page.with_node(
                    bounds.right, bounds.bottom, density(self.configuration), BACK_TO_HOME, reader_palette, submit,
                ));
            }
            Route::NeedsHost(effect) => (match effect {
                HomeEffect::EditSearch { .. } => "Text entry requires a connected editor.",
                HomeEffect::OpenPicker | HomeEffect::RepickRecent(_) | HomeEffect::RequestAccess => {
                    "Opening files requires a connected document provider."
                }
                _ => "This action is unavailable in this reader.",
            }, submit),
        };
        let split = (bounds.bottom / 2).min((80.0 * density(self.configuration)) as i32);
        let controls = [
            ui!(text(IRect::new(0, 0, bounds.right, split), None, message)),
            ui!(button(IRect::new(0, split, bounds.right, 2 * split), None,
                "Back to Home", BACK_TO_HOME, true)),
        ];
        Some(submit(&ui!(frame(bounds, None, &controls))))
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    fn present_open_failure<E>(&self, submit: impl FnOnce(&Node<'_>) -> Option<Result<(), E>>)
        -> Option<Result<(), E>>
    {
        let Route::External(flow) = &self.route else { return None; };
        let failure = flow.failure()?;
        Some(failure.with_node(self.metrics.bounds(), density(self.configuration), font_scale(self.configuration),
            BACK_TO_HOME, submit).unwrap_or(Ok(())))
    }

    fn view<H: AppHost>(&self, frame: Frame<'_, H>) -> Result<(), H::Error> {
        // System night mode is not proof of the mounted controls’ Material foreground.
        #[cfg(all(target_os = "android", feature = "external-document-picker"))]
        if matches!(&self.route, Route::External(flow) if flow.failure().is_some()) {
            return self.present_open_failure(|root| {
                #[cfg(feature = "external-pdf-zoom")]
                { self.zoom_gate.present_stock(root, || frame.present(root)) }
                #[cfg(not(feature = "external-pdf-zoom"))]
                { Some(frame.present(root)) }
            }).unwrap_or(Ok(()));
        }
        #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
        {
            let mut frame = Some(frame);
            if let Route::External(flow) = &self.route && let Some(result) = flow.zoom_view(
                self.metrics.bounds(), density(self.configuration), font_scale(self.configuration), BACK_TO_HOME,
                |root| frame.take().unwrap().present(root),
            ) { return result; }
            // A replacement route also crosses the actual host boundary. None
            // from with_node is NOT an image-free presentation.
            return self.with_node(ReaderPalette::Inherit, |root| {
                self.zoom_gate.present_stock(root,|| frame.take().unwrap().present(root)).unwrap_or(Ok(()))
            }).unwrap_or(Ok(()));
        }
        #[cfg(not(all(target_os = "android", feature = "external-pdf-zoom")))]
        self.with_node(ReaderPalette::Inherit, |root| frame.present(root)).unwrap_or(Ok(()))
    }
}

// Exported data, not a JNI entry. Keeps a small packaging marker in the
// stripped cdylib so Gradle cannot silently pair it with a missing SAF jar.
#[cfg(all(target_os = "android", feature = "external-document-picker"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_SAF_PACKAGING: [u8; b"\0alldoc.require.saf-document.v1\0".len()] =
    *b"\0alldoc.require.saf-document.v1\0";

// The PDF bridge is optional: its presence requires this capability, not vice versa.
#[cfg(all(target_os = "android", feature = "external-pdf-reader"))]
#[used]
#[unsafe(no_mangle)]
pub static ALLDOC_PDF_READER_CAPABILITY: [u8; b"\0alldoc.capability.pdf-reader.v1\0".len()] =
    *b"\0alldoc.capability.pdf-reader.v1\0";

#[cfg(all(target_os = "android", feature = "external-document-picker"))]
fn start() -> Result<(), native_ui::android::LaunchError> {
    use native_ui::android::ActivityActivation;
    #[cfg(feature = "external-pdf-reader")]
    let bind = smallthingz_native_ui::alldoc::AndroidReaderServices::bind;
    #[cfg(not(feature = "external-pdf-reader"))]
    let bind = smallthingz_native_ui::saf::DocumentPicker::bind;
    native_ui::android::run_with_service(
        Shell::default(),
        None,
        bind,
        |shell, event, activation| {
            #[cfg(feature = "external-pdf-zoom")]
            let gate = std::rc::Rc::clone(&shell.zoom_gate);
            shell.reduce(event, |expected| match activation {
                Some(ActivityActivation::Service(Ok((service, wake)))) => {
                    #[cfg(feature = "external-pdf-reader")]
                    let flow = external_picker::Flow::start(service.picker(), wake, service.pdf(), expected);
                    #[cfg(not(feature = "external-pdf-reader"))]
                    let flow = external_picker::Flow::start(service, wake, expected);
                    #[cfg(feature = "external-pdf-zoom")]
                    let flow = {
                        let mut flow = flow;
                        flow.attach_zoom(gate, wake.clone());
                        flow
                    };
                    Some(Route::External(flow))
                }
                _ => None,
            })
        },
        Shell::ready,
        Shell::view,
    )
}

#[cfg(all(target_os = "android", not(feature = "external-document-picker")))]
fn start() -> Result<(), native_ui::android::LaunchError> {
    native_ui::run(Shell::default(), Shell::update, Shell::view)
}

#[cfg(target_os = "android")]
native_ui::android_activity!(start);

#[cfg(test)]
mod tests {
    use super::*;
    use native_ui::dsl::Content;

    fn button(root: &Node<'_>, name: &str) -> Option<ActionId> {
        match root.content {
            Content::Button { label, action, enabled: true, .. } if label == name => Some(action),
            Content::Frame { children } => children.iter().find_map(|child| button(child, name)),
            _ => None,
        }
    }

    fn click(shell: &mut Shell, label: &str) {
        let action = shell.with_node(ReaderPalette::Inherit, |root| button(root, label)).flatten().expect(label);
        assert!(!shell.update(AppEvent::Action(action)).is_empty());
    }

    fn contains(root: &Node<'_>, expected: &str) -> bool {
        match root.content {
            Content::Text { text } => text == expected,
            #[cfg(target_os = "android")]
            Content::SelectableText { field } => field.field.value == expected,
            Content::Frame { children } => children.iter().any(|child| contains(child, expected)),
            _ => false,
        }
    }

    #[test]
    fn reader_palette_changes_only_the_root_fill_when_the_host_matches() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Open Office guide example");
        let appearance = appearance::AppAppearance::default();
        let unneeded_resource = |_| -> Result<u32, ()> { Err(()) };
        let day = appearance.resolve(false, 30, unneeded_resource);
        let night = appearance.resolve(true, 30, unneeded_resource);
        assert_ne!(day.theme.background, night.theme.background);
        let scene = |palette| shell.with_node(palette, |root| {
            assert!(contains(root, "AllDoc field guide"));
            assert_eq!(button(root, "Back to Home"), Some(BACK_TO_HOME));
            assert_eq!(button(root, "Next text"), Some(ActionId(0x2501)));
            (root.bounds, root.background)
        }).expect("reader scene");
        let (bounds, inherited) = scene(ReaderPalette::Inherit);
        assert_eq!(inherited, None);
        assert_eq!(scene(ReaderPalette::HostMatched(&day.theme)), (bounds, Some(day.theme.background)));
        assert_eq!(scene(ReaderPalette::HostMatched(&night.theme)), (bounds, Some(night.theme.background)));
    }

    #[test]
    fn visible_home_action_opens_real_rtf_and_keeps_paragraph_on_rotation() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(1080, 1920)));
        click(&mut shell, "Open Office guide example");
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")), Some(true));
        click(&mut shell, "Next text");
        shell.update(AppEvent::Resized(WindowMetrics::new(1920, 1080)));
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| (root.bounds, contains(root,
            "Normal view scrolls vertically.\nPresent view shows one page at a time.\nSecond page\nKeep a notebook close and a reading list short."))),
                   Some((IRect::new(0, 0, 1920, 1080), true)));
        click(&mut shell, "Back to Home");
        click(&mut shell, "Open Office guide example");
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")), Some(true));
        shell.update(AppEvent::Closed);
        assert!(shell.with_node(ReaderPalette::Inherit, |_| ()).is_none());
    }

    #[test]
    fn stale_action_keeps_the_current_visible_buttons_valid() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        let guide = "Open Office guide example";
        let old = shell.with_node(ReaderPalette::Inherit, |root| button(root, guide)).flatten().unwrap();
        shell.update(AppEvent::Resized(WindowMetrics::new(640, 360)));
        let current = shell.with_node(ReaderPalette::Inherit, |root| button(root, guide)).flatten().unwrap();
        assert_ne!(old, current);
        for stale in [old, BACK_TO_HOME] {
            assert!(shell.update(AppEvent::Action(stale)).is_empty());
            assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| button(root, guide)).flatten(), Some(current));
        }
        assert!(!shell.update(AppEvent::Action(current)).is_empty());
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "AllDoc field guide")), Some(true));
    }

    fn shell_with_picker() -> Shell {
        Shell { home: Home::session(true), ..Shell::default() }
    }

    #[test]
    fn unavailable_picker_retains_request_and_returns_to_selected_library_tab() {
        let mut shell = shell_with_picker();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Library");
        click(&mut shell, "Open a document");
        assert!(matches!(shell.route, Route::NeedsHost(HomeEffect::OpenPicker)));
        click(&mut shell, "Back to Home");
        assert!(shell.with_node(ReaderPalette::Inherit, |root| button(root, "Library (selected)")).flatten().is_some());
    }

    #[test]
    fn only_a_current_home_picker_action_consumes_the_launcher() {
        let mut shell = shell_with_picker();
        let unexpected = |_| panic!("unexpected picker launch");
        shell.reduce(AppEvent::Opened(WindowMetrics::new(360, 640)), unexpected);
        click(&mut shell, "Library");
        let picker = |shell: &Shell| shell.with_node(ReaderPalette::Inherit, |n| button(n, "Open a document")).flatten().unwrap();
        let stale = picker(&shell);
        shell.reduce(AppEvent::Resized(WindowMetrics::new(640, 360)), unexpected);
        let current = picker(&shell);
        assert_ne!(current, stale);
        assert!(shell.reduce(AppEvent::Action(stale), unexpected).is_empty());

        let mut launches = 0;
        shell.reduce(AppEvent::Action(current), |expected| {
            assert!(expected.is_none());
            launches += 1;
            None
        });
        assert_eq!(launches, 1);
        assert!(matches!(shell.route, Route::NeedsHost(HomeEffect::OpenPicker)));
        assert!(shell.reduce(AppEvent::Action(current), unexpected).is_empty());
        shell.reduce(AppEvent::Action(BACK_TO_HOME), unexpected);
        assert!(shell.with_node(ReaderPalette::Inherit, |n| button(n, "Library (selected)")).flatten().is_some());
        shell.reduce(AppEvent::Closed, unexpected);
    }

    #[cfg(all(target_os = "android", feature = "external-document-picker"))]
    #[test]
    fn service_ready_ignores_routes_without_a_pending_owner() {
        let mut shell = Shell::default();
        assert!(shell.ready().is_empty());
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        assert!(shell.ready().is_empty());
        click(&mut shell, "Open Office guide example");
        assert!(shell.ready().is_empty());
        shell.update(AppEvent::Closed);
        assert!(shell.ready().is_empty());
    }

    #[test]
    fn cold_home_reports_empty_session_and_unavailable_catalogs_without_retry() {
        let mut shell = shell_with_picker();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 800)));
        let check = |shell: &Shell, message, retry| {
            shell.with_node(ReaderPalette::Inherit, |root| {
                assert!(contains(root, message));
                assert!(button(root, retry).is_none());
                assert!(button(root, "Open a document").is_some());
            }).unwrap();
        };
        check(&shell, "No documents opened this session.", "Retry recent documents");
        click(&mut shell, "Library");
        check(&shell, "Library browsing is unavailable.", "Retry library results");
        click(&mut shell, "Folders");
        check(&shell, "Folder browsing is unavailable.", "Retry locations");

        let mut shell = Shell { home: Home::session(false), ..Shell::default() };
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 800)));
        shell.with_node(ReaderPalette::Inherit, |root| {
            assert!(contains(root, "Document picking is unavailable."));
            assert!(button(root, "Open a document").is_none());
        }).unwrap();
    }

    #[test]
    fn recent_scene_requests_only_its_exact_target_and_clears_on_close() {
        let mut shell = shell_with_picker();
        let size = WindowMetrics::new(360, 800);
        let uri = ContentUri::parse("content://opaque/document/a%2Fb").unwrap();
        let repick = |shell: &Shell| shell.with_node(ReaderPalette::Inherit, |root|
            button(root, "Recent 1 · Select again: Notes.rtf")).flatten();
        shell.home.record_session_open(uri.clone(), Some("Notes.rtf".into()), "Unnamed document");
        shell.update(AppEvent::Opened(size));
        let stale = repick(&shell).unwrap();
        shell.update(AppEvent::Resized(WindowMetrics::new(800, 360)));
        let current = repick(&shell).unwrap();
        assert_ne!(stale, current);
        let unexpected = |_| panic!("stale action must not launch any picker");
        assert!(shell.reduce(AppEvent::Action(stale), unexpected).is_empty());
        shell.reduce(AppEvent::Action(current), |expected| {
            assert!(expected.as_ref() == Some(&uri));
            None // provider is not attached
        });
        assert!(matches!(shell.route, Route::NeedsHost(HomeEffect::RepickRecent(_))));
        click(&mut shell, "Back to Home");
        let before_close = repick(&shell).expect("unavailable launch did not change history");
        shell.update(AppEvent::Closed);
        shell.update(AppEvent::Opened(size));
        assert!(repick(&shell).is_none());
        assert!(shell.reduce(AppEvent::Action(before_close), unexpected).is_empty());
    }

    #[cfg(all(target_os = "android", feature = "external-pdf-zoom"))]
    #[test]
    fn zoom_controls_invalidate_on_unit_sample_withdrawal_and_return() {
        let unit = WindowConfiguration::new(1.0, 1.0, Some(false));
        let night = WindowConfiguration::new(1.0, 1.0, Some(true));
        let mut geometry = Vec::new();
        for (previous, next, redraw) in [
            (None, unit, true), (unit, night, false), (night, None, true),
            (None, None, false), (None, unit, true),
        ] {
            let changes = update_zoom_controls(previous, next, |scales| geometry.push(scales));
            assert_eq!(!changes.is_empty(), redraw);
        }
        assert_eq!(geometry, [Some((1.0, 1.0)), None, Some((1.0, 1.0))]);
    }

    fn home_target(shell: &Shell, label: &str) -> Option<(IRect, ActionId)> {
        shell.with_node(ReaderPalette::Inherit, |root| library::test_home_button(root, label)).flatten()
    }

    #[test]
    fn home_font_reflows_on_either_startup_order_but_keeps_capped_actions() {
        let guide = "Open Office guide example";
        let large = WindowConfiguration::new(1.0, 2.0, None);
        for config_first in [true, false] {
            let mut shell = Shell::default();
            if config_first { shell.update(AppEvent::WindowConfiguration(large)); }
            shell.update(AppEvent::Opened(WindowMetrics::new(480, 960)));
            if !config_first {
                let (rect, id) = home_target(&shell, guide).unwrap();
                assert_eq!(rect, IRect::new(12, 48, 468, 96));
                assert!(!shell.update(AppEvent::WindowConfiguration(large)).is_empty());
                assert!(shell.update(AppEvent::Action(id)).is_empty());
            }
            let tall = home_target(&shell, guide).unwrap();
            assert_eq!(tall.0, IRect::new(12, 66, 468, 132));
            assert!(shell.update(AppEvent::WindowConfiguration(
                WindowConfiguration::new(1.0, 2.0, Some(true)))).is_empty());
            assert_eq!(home_target(&shell, guide), Some(tall));
            shell.update(AppEvent::Resized(WindowMetrics::new(480, 280)));
            let capped = home_target(&shell, guide).unwrap();
            assert_eq!(capped.0, IRect::new(12, 40, 468, 80));
            assert!(shell.update(AppEvent::WindowConfiguration(None)).is_empty());
            assert_eq!(home_target(&shell, guide), Some(capped));
            shell.update(AppEvent::WindowConfiguration(WindowConfiguration::new(2.0, 1.0, None)));
            assert_ne!(home_target(&shell, guide).unwrap().1, capped.1);
            assert!(shell.update(AppEvent::Action(capped.1)).is_empty());
        }
    }

    #[test]
    fn home_font_round_trip_keeps_the_result_anchor_and_retires_hidden_targets() {
        let mut shell = shell_with_picker();
        for i in 1..=40 {
            let uri = ContentUri::parse(&format!("content://test/document/{i}")).unwrap();
            shell.home.record_session_open(uri, Some(format!("File {i}")), "Unnamed");
        }
        let first = "Recent 18 · Select again: File 18"; // item 24 incl guide and heading
        let last = "Recent 7 · Select again: File 7";
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 732)));
        click(&mut shell, "Next results");
        click(&mut shell, "Next results");
        let first_rect = home_target(&shell, first).unwrap().0;
        assert_eq!(first_rect, IRect::new(12, 48, 468, 96));
        let old = home_target(&shell, last).unwrap().1;
        shell.update(AppEvent::WindowConfiguration(WindowConfiguration::new(1.0, 2.0, None)));
        // 7 items per page instead of 12; starts at item 21, still contains 24.
        assert_eq!(home_target(&shell, first).unwrap().0, IRect::new(12, 264, 468, 330));
        assert!(home_target(&shell, last).is_none());
        assert!(shell.reduce(AppEvent::Action(old), |_| panic!("retired row launched picker")).is_empty());
        let (prev, _) = home_target(&shell, "Previous results").unwrap();
        let (next, _) = home_target(&shell, "Next results").unwrap();
        assert_eq!((prev.top, next.top, prev.bottom, next.bottom), (528, 528, 594, 594));
        assert!(prev.right <= next.left);
        // These transitions retire the scene, but not the Recents cursor.
        click(&mut shell, "Settings");
        assert!(matches!(shell.route, Route::NeedsHost(HomeEffect::Settings)));
        click(&mut shell, "Back to Home");
        let large_rect = IRect::new(12, 264, 468, 330);
        assert_eq!(home_target(&shell, first).unwrap().0, large_rect);
        click(&mut shell, "Library");
        click(&mut shell, "Recents");
        assert_eq!(home_target(&shell, first).unwrap().0, large_rect);
        shell.update(AppEvent::WindowConfiguration(None));
        assert_eq!(home_target(&shell, first).unwrap().0, first_rect);
        assert_ne!(home_target(&shell, last).unwrap().1, old);
        click(&mut shell, "Next results");
        assert!(home_target(&shell, first).is_none());
        click(&mut shell, "Previous results");
        assert_eq!(home_target(&shell, first).unwrap().0, first_rect);
    }

    #[test]
    fn live_home_resize_keeps_file_previous_and_next_in_distinct_native_slots() {
        let mut shell = shell_with_picker();
        for i in 1..=23 {
            let uri = ContentUri::parse(&format!("content://test/document/{i}")).unwrap();
            shell.home.record_session_open(uri, Some(format!("File {i}")), "Unnamed");
        }
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 336)));
        for _ in 0..5 { click(&mut shell, "Next results"); } // first logical item 20
        let shape = |s: &Shell, both| s.with_node(ReaderPalette::Inherit, |root| {
            let Content::Frame { children: groups } = root.content else { panic!("Home") };
            let Content::Frame { children } = groups[0].content else { panic!("upper") };
            let (pager, items) = children.split_last().unwrap();
            let Content::Frame { children: slots } = pager.content else { panic!("pager is not a group") };
            assert_eq!(slots.len(), 2);
            assert!(matches!(slots[0].content, Content::Button { label: "Previous results", enabled: true, .. }));
            if both {
                assert!(matches!(slots[1].content, Content::Button { label: "Next results", enabled: true, .. }));
            } else {
                assert_eq!(slots[1].bounds, IRect::new(0, 0, 0, 0));
                assert!(matches!(slots[1].content, Content::Frame { children: [] }));
                assert!(matches!(items.last().unwrap().content,
                    Content::Button { label: "Recent 1 · Select again: File 1", .. }));
            }
            (items.len(), pager.bounds)
        }).unwrap();
        let (old_items, band) = shape(&shell, true);
        assert_eq!(band, IRect::new(12, 240, 468, 288));
        let prev = home_target(&shell, "Previous results").unwrap().1;
        let next = home_target(&shell, "Next results").unwrap().1;
        shell.update(AppEvent::Resized(WindowMetrics::new(480, 396)));
        // Same model and logical anchor. A new file occupies the old pager's pixels,
        // but now its parent slot used to be a Frame, not a file/arrow Button.
        assert_eq!(shape(&shell, false), (old_items + 1, IRect::new(12, 288, 468, 336)));
        assert_eq!(home_target(&shell, "Recent 1 · Select again: File 1").unwrap().0, band);
        for old in [prev, next] {
            assert!(shell.reduce(AppEvent::Action(old), |_| panic!("retired pager launched picker")).is_empty());
        }
        click(&mut shell, "Previous results");
        assert!(home_target(&shell, "Recent 1 · Select again: File 1").is_none());
    }

    #[test]
    fn reader_uses_resource_density_across_viewports_and_at_constant_size() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(480, 960)));
        click(&mut shell, "Open Office guide example");
        let back_height = |s: &Shell| s.with_node(ReaderPalette::Inherit, |root| {
            assert_eq!(root.background, None);
            let Content::Frame { children } = root.content else { panic!("reader frame") };
            children[0].bounds.bottom - children[0].bounds.top
        }).unwrap();
        assert_eq!(back_height(&shell), 56);
        let sampled = AppEvent::WindowConfiguration(WindowConfiguration::new(1.5, 1.0, Some(true)));
        assert!(!shell.update(sampled).is_empty());
        assert_eq!(back_height(&shell), 84);
        assert!(shell.update(sampled).is_empty());
        shell.update(AppEvent::Resized(WindowMetrics::new(1600, 800)));
        assert_eq!(back_height(&shell), 84);
        shell.update(AppEvent::WindowConfiguration(None));
        assert_eq!(back_height(&shell), 56);
    }

    #[test]
    fn font_only_change_reflows_the_current_external_slice_not_the_route() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        let bytes = format!(r"{{\rtf1 {}tail}}", r"\u26085?word ".repeat(1000));
        let doc = document::read_external(bytes.as_bytes(), &mut || false).unwrap();
        shell.route = Route::Reader(reading_scene::Reader::from_external(doc));
        let scene = |s: &Shell| s.with_node(ReaderPalette::Inherit, |root| {
            let Content::Frame { children } = root.content else { panic!("reader frame") };
            let text = reading_scene::test_body_value(&children[3], true);
            assert!(text.contains('日'));
            (text.as_ptr(), text.len(), children[3].bounds)
        }).unwrap();
        let configure = |s: &mut Shell, font| s.update(AppEvent::WindowConfiguration(
            WindowConfiguration::new(1.0, font, Some(false))));
        configure(&mut shell, 1.0);
        let first = scene(&shell);
        click(&mut shell, "Next text");
        let normal = scene(&shell);
        assert_ne!(first.0, normal.0);
        assert!(!configure(&mut shell, 2.0).is_empty());
        let larger = scene(&shell);
        assert_eq!(larger.2, normal.2); // dp geometry did not scale with the font
        assert!(larger.1 < normal.1 && larger.1 > 0);
        assert!((larger.0.addr()..larger.0.addr() + larger.1).contains(&normal.0.addr()));
        configure(&mut shell, 1.0);
        assert_eq!(scene(&shell), normal);
    }
}
