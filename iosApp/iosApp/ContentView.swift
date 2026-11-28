import SwiftUI
import UIKit
import ComposeApp
import FirebaseCore

struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        let google = GoogleSignIn()
        let controller = MainViewControllerKt.MainViewController(
            google: google, apiKey: FirebaseApp.app()!.options.apiKey!, bundleId: Bundle.main.bundleIdentifier!
        )
        google.controller = controller
        return controller
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}

struct ContentView: View {
    var body: some View {
        ComposeView()
            .ignoresSafeArea(.keyboard)
    }
}
