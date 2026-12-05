//! AllDoc's NativeActivity entry and navigation for the mounted Rust scenes.
pub mod appearance;
pub mod document;
pub mod drafts;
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

use library::{Home, HomeEffect, Load, Refresh, Scene};
use native_ui::{
    IRect,
    app::{AppChanges, AppEvent, AppHost, Frame, WindowMetrics},
    dsl::{ActionId, Node},
    ui,
};
use smallthingz_native_ui::alldoc::ReaderPalette;

// Home allocates in 0x4000_0000..0x8000_0000. Reader owns 0x2500 and 0x2501.
const BACK_TO_HOME: ActionId = ActionId(0xff00_0001);

enum Route {
    Unmounted,
    Home(Scene),
    OfficeGuide(reading_scene::Reader),
    NeedsHost(HomeEffect),
}

struct Shell {
    home: Home,
    route: Route,
    metrics: WindowMetrics,
}

fn unavailable_library() -> Load {
    Load::Failed("Local library access is unavailable.".into())
}

impl Default for Shell {
    fn default() -> Self {
        let mut home = Home::default();
        for target in [Refresh::Recents, Refresh::Library, Refresh::Locations] {
            home.set_load(target, unavailable_library());
        }
        Self {
            home,
            route: Route::Unmounted,
            metrics: WindowMetrics::new(0, 0),
        }
    }
}

// This host reports physical window pixels but no display density. Keep both
// scenes on the same bounded scale, including after rotation/split-screen resize.
fn window_scale(metrics: WindowMetrics) -> f32 {
    (metrics.width.min(metrics.height) as f32 / 360.0).clamp(1.0, 4.0)
}

impl Shell {
    fn show_home(&mut self) {
        let size = self.metrics;
        self.route = Route::Home(self.home.scene(size.width, size.height, window_scale(size), &[]));
    }

    fn update(&mut self, event: AppEvent) -> AppChanges {
        match event {
            AppEvent::Opened(size) | AppEvent::Resized(size) => {
                self.metrics = size;
                if matches!(self.route, Route::Home(_) | Route::Unmounted) {
                    self.show_home();
                }
            }
            AppEvent::Action(action) => match &mut self.route {
                Route::Home(scene) => match self.home.activate(scene, action) {
                    Some(HomeEffect::OpenOfficeGuideExample) => {
                        self.route = Route::OfficeGuide(reading_scene::Reader::open_example());
                    }
                    Some(HomeEffect::Refresh(request)) => {
                        self.home.finish_refresh(request, unavailable_library());
                        self.show_home();
                    }
                    Some(effect) => self.route = Route::NeedsHost(effect),
                    None if self.home.owns(scene) => return AppChanges::NONE,
                    None => self.show_home(),
                },
                Route::OfficeGuide(_) | Route::NeedsHost(_) if action == BACK_TO_HOME => {
                    self.show_home();
                }
                Route::OfficeGuide(reader) => {
                    if !reader.activate(action) {
                        return AppChanges::NONE;
                    }
                }
                _ => return AppChanges::NONE,
            },
            AppEvent::Closed => {
                self.route = Route::Unmounted;
                return AppChanges::NONE;
            }
            _ => return AppChanges::NONE,
        }
        AppChanges::ALL
    }

    fn with_node<R>(
        &self,
        reader_palette: ReaderPalette<'_>,
        submit: impl FnOnce(&Node<'_>) -> R,
    ) -> Option<R> {
        let bounds = self.metrics.bounds();
        let scale = window_scale(self.metrics);
        Some(match &self.route {
            Route::Unmounted => return None,
            Route::Home(scene) => scene.with_node(submit),
            Route::OfficeGuide(reader) => {
                reader.with_node(bounds.right, bounds.bottom, scale, BACK_TO_HOME, reader_palette, submit)
            }
            Route::NeedsHost(effect) => {
                let message = match effect {
                    HomeEffect::EditSearch { .. } => "Text entry requires a connected editor.",
                    HomeEffect::OpenPicker | HomeEffect::RequestAccess => {
                        "Opening files requires a connected document provider."
                    }
                    _ => "This action is unavailable in this reader.",
                };
                let split = (bounds.bottom / 2).min((80.0 * scale) as i32);
                let controls = [
                    ui!(text(IRect::new(0, 0, bounds.right, split), None, message)),
                    ui!(button(IRect::new(0, split, bounds.right, 2 * split), None,
                        "Back to Home", BACK_TO_HOME, true)),
                ];
                submit(&ui!(frame(bounds, None, &controls)))
            }
        })
    }

    fn view<H: AppHost>(&self, frame: Frame<'_, H>) -> Result<(), H::Error> {
        // Frame metrics do not identify the native theme or its foreground.
        self.with_node(ReaderPalette::Inherit, |root| frame.present(root)).unwrap_or(Ok(()))
    }
}

#[cfg(target_os = "android")]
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
            assert_eq!(button(root, "Next paragraph"), Some(ActionId(0x2501)));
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
        click(&mut shell, "Next paragraph");
        shell.update(AppEvent::Resized(WindowMetrics::new(1920, 1080)));
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| (root.bounds, contains(root, "Normal view scrolls vertically."))),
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

    #[test]
    fn unavailable_picker_retains_request_and_returns_to_selected_library_tab() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 640)));
        click(&mut shell, "Library");
        click(&mut shell, "Open a document");
        assert!(matches!(shell.route, Route::NeedsHost(HomeEffect::OpenPicker)));
        click(&mut shell, "Back to Home");
        assert!(shell.with_node(ReaderPalette::Inherit, |root| button(root, "Library (selected)")).flatten().is_some());
    }

    #[test]
    fn retry_without_a_provider_returns_to_a_settled_home() {
        let mut shell = Shell::default();
        shell.update(AppEvent::Opened(WindowMetrics::new(360, 800)));
        click(&mut shell, "Retry recent documents");
        assert_eq!(shell.with_node(ReaderPalette::Inherit, |root| contains(root, "Local library access is unavailable.")), Some(true));
        assert!(shell.with_node(ReaderPalette::Inherit, |root| button(root, "Retry recent documents")).flatten().is_some());
    }

    #[test]
    fn window_scale_tracks_short_side_and_is_bounded() {
        for (width, height, expected) in [(0, 0, 1.0), (240, 900, 1.0),
                (1080, 1920, 3.0), (1920, 1080, 3.0), (4800, 3200, 4.0)] {
            assert_eq!(window_scale(WindowMetrics::new(width, height)), expected);
        }
    }
}
