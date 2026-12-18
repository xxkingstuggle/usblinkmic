import SwiftUI
import AppKit
import Contracts
import Core
import UI

@main struct USBLinkMicApp: App {
    private let controller = SessionController(wifiAutoConnect: true)
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate

    var body: some Scene {
        Window("USB LinkMic", id: "main") {
            MainWindowHostView(controller: controller) {
                delegate.controller = controller
                controller.boot()
            }
        }
        .defaultSize(width: 1000, height: 690)
        .commands {
            CommandGroup(replacing: .appInfo) {
                Button("关于 USB LinkMic") {
                    delegate.showAboutWindow()
                }
                Divider()
                Button("访问官网 myzjx.com") {
                    NSWorkspace.shared.open(USBLinkMicBrand.productURL)
                }
            }
            CommandMenu("连接") {
                Button("刷新") { controller.send(.refresh, source: .ui) }.keyboardShortcut("r")
                Button("全部停止") { controller.send(.stopAll, source: .ui) }.keyboardShortcut(".")
            }
        }

        MenuBarExtra {
            MenuBarPopoverHostView(controller: controller)
        } label: {
            MenuBarLabelHostView(badgeStore: controller.menuBarBadge)
        }
        .menuBarExtraStyle(.window)
    }
}

private struct MainWindowHostView: View {
    @ObservedObject var controller: SessionController
    let onAppear: () -> Void

    var body: some View {
        RootView(
            snapshot: controller.snapshot,
            telemetry: controller.telemetry,
            send: { controller.send($0, source: .ui) }
        )
        .frame(minWidth: 800, minHeight: 560)
        .onAppear(perform: onAppear)
    }
}

private struct MenuBarPopoverHostView: View {
    @ObservedObject var controller: SessionController

    var body: some View {
        MenuBarConsoleView(
            snapshot: controller.snapshot,
            telemetry: controller.telemetry,
            send: { controller.send($0, source: .menuBar) }
        )
    }
}

private struct MenuBarLabelHostView: View {
    @ObservedObject var badgeStore: MenuBarBadgeStore

    var body: some View {
        MenuBarLabelView(badge: badgeStore.state)
    }
}

@MainActor final class AppDelegate: NSObject, NSApplicationDelegate {
    weak var controller: SessionController?
    private let termination = TerminationCoordinator()
    private var aboutWindow: NSWindow?

    func showAboutWindow() {
        if let existing = aboutWindow {
            NSApp.activate(ignoringOtherApps: true)
            existing.makeKeyAndOrderFront(nil)
            return
        }
        let hostingController = NSHostingController(rootView: AboutUSBLinkMicWindowView())
        let window = NSWindow(contentViewController: hostingController)
        window.title = "关于 USB LinkMic"
        window.styleMask = [.titled, .closable]
        window.isReleasedWhenClosed = false
        window.center()
        aboutWindow = window
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        termination.requestTermination(controller: controller) { shouldTerminate in
            NSApp.reply(toApplicationShouldTerminate: shouldTerminate)
        }
    }
}
