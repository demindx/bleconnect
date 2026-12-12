import SwiftUI

@main
struct BLEConnectApp: App {
    @StateObject private var vm = SessionViewModel()

    var body: some Scene {
        WindowGroup {
            ContentView(vm: vm)
        }
    }
}
