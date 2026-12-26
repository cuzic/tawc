//! Android system integration tests. These drive Android-facing paths such as
//! Back dispatch and fullscreen restoration, then assert the Wayland client
//! observes the expected compositor behavior.

use tawc_integration::adb;
use tawc_integration::debug_app::DebugApp;
use tawc_integration::helpers::{
    assert_compositor_clean, ensure_wayland_debug_app, start_wayland_debug_popup_switch,
    start_wayland_debug_touch, TIMEOUT,
};
use tawc_integration::GraphicsBackend;

const BACKEND: GraphicsBackend = GraphicsBackend::Cpu;
const WAYLAND_DEBUG_ENV: &str = "";

fn inject_touch(kind: &str) {
    let output = adb::inject_touch(kind).unwrap_or_else(|e| panic!("inject-touch {kind}: {e}"));
    assert!(
        output.status.success(),
        "inject-touch {kind} failed: stdout={} stderr={}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
}

fn press_back(label: &str) {
    // adb::back() only returns Ok on broker success.
    adb::back().unwrap_or_else(|e| panic!("{label}: {e}"));
}

#[test]
fn test_xdg_configure_state_always_fullscreen() {
    // Saya: top-level windows stay xdg-fullscreen (Chrome --kiosk needs it);
    // the compositor only changes their size.
    tawc_integration::helpers::test_init();
    let binary = ensure_wayland_debug_app();

    let mut normal = DebugApp::start(BACKEND, &binary, "scale", "")
        .expect("start non-fullscreen debug app");
    normal
        .wait_for_tag_value("CONFIGURE_STATE", "fullscreen", TIMEOUT)
        .expect("non-fullscreen app should still be configured fullscreen");
    assert!(
        normal
            .payloads_with_tag("CONFIGURE_STATE")
            .iter()
            .all(|s| s != "maximized"),
        "app received a maximized configure"
    );
    normal.stop().expect("normal debug app failed to stop cleanly");
    assert_compositor_clean();
}

#[test]
fn test_back_sends_back_key_without_leaving_fullscreen() {
    // Saya: a client's fullscreen request does not make the Activity
    // immersive, so the first Back goes straight to the client.
    tawc_integration::helpers::test_init();
    let mut app = start_wayland_debug_touch(BACKEND, WAYLAND_DEBUG_ENV);
    app.wait_for_tag_value("CONFIGURE_STATE", "fullscreen", TIMEOUT)
        .expect("fullscreen-requesting app should be configured fullscreen");

    press_back("input back");
    app.wait_for_tag_value("KEY", "158", TIMEOUT)
        .expect("first back should inject KEY_BACK");
    assert!(
        app.payloads_with_tag("CONFIGURE_STATE").iter().all(|s| s != "maximized"),
        "back must not leave fullscreen"
    );

    app.stop()
        .expect("fullscreen debug app failed to stop cleanly");
    assert_compositor_clean();
}

#[test]
fn test_back_dismisses_grabbed_popup_before_restoring_fullscreen() {
    tawc_integration::helpers::test_init();
    let mut app = start_wayland_debug_popup_switch(BACKEND, WAYLAND_DEBUG_ENV);
    app.wait_for_tag_value("CONFIGURE_STATE", "fullscreen", TIMEOUT)
        .expect("popup switch scene should start fullscreen");
    inject_touch("tap-menu-a");
    app.wait_for_tag_value("SURFACE_READY", "popup", TIMEOUT)
        .expect("first grabbed popup ready");
    let maximized_before = app
        .payloads_with_tag("CONFIGURE_STATE")
        .iter()
        .filter(|s| *s == "maximized")
        .count();

    press_back("input back");
    app.wait_for_tag_value("POPUP_DONE", "", TIMEOUT)
        .expect("grabbed popup dismissed after back");
    let maximized_after = app
        .payloads_with_tag("CONFIGURE_STATE")
        .iter()
        .filter(|s| *s == "maximized")
        .count();
    assert_eq!(
        maximized_after, maximized_before,
        "back should dismiss popup before restoring fullscreen"
    );

    app.stop()
        .expect("popup switch debug app failed to stop cleanly");
    assert_compositor_clean();
}
