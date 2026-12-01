import SwiftUI
import BackgroundTasks
import SharedUI

@main
struct iOSApp: App {
    @Environment(\.scenePhase) private var scenePhase

    init() {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: "id.rakeepsake.refresh",
            using: nil
        ) { task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            Self.scheduleBackgroundRefresh()
            IosAppRuntime.shared.runBackgroundRefresh(
                onSuccess: { refreshTask.setTaskCompleted(success: true) },
                onFailure: { refreshTask.setTaskCompleted(success: false) }
            )
        }
    }

    var body: some Scene {
        WindowGroup {
            ContentView()
                .onOpenURL { url in
                    IosAppRuntime.shared.handleIncomingUrl(url: url.absoluteString)
                }
        }
        .onChange(of: scenePhase) { newPhase in
            if newPhase == .background {
                Self.scheduleBackgroundRefresh()
            }
        }
    }

    private static func scheduleBackgroundRefresh() {
        let req = BGAppRefreshTaskRequest(identifier: "id.rakeepsake.refresh")
        req.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(req)
    }
}
