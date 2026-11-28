import AuthenticationServices
import ComposeApp
import CryptoKit
import FirebaseAppCheck
import FirebaseCore
import Foundation
import UIKit

private func base64URL(_ bytes: Data) -> String {
    bytes.base64EncodedString().replacingOccurrences(of: "+", with: "-")
        .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
}

final class GoogleSignIn: NSObject, IosGoogleProvider, ASWebAuthenticationPresentationContextProviding {
    weak var controller: UIViewController?
    private var anchor: UIWindow?
    private var session: ASWebAuthenticationSession?

    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        anchor ?? ASPresentationAnchor()
    }

    func cancelAuthorization() {
        DispatchQueue.main.async { [weak self] in self?.session?.cancel() }
    }

    func attest(callback: IosAttestationCallback) {
        Task { @MainActor in
            do {
                let token = try await AppCheck.appCheck().token(forcingRefresh: false)
                callback.succeeded(token: token.token)
            } catch {
                callback.failed(message: "Firebase could not verify this app. Check the App Check registration for this device.")
            }
        }
    }

    func authorize(scopes: [String], callback: IosGoogleCallback) {
        guard let window = controller?.viewIfLoaded?.window, let clientID = FirebaseApp.app()?.options.clientID else {
            callback.failed(message: "The Google sign-in window is unavailable.")
            return
        }
        let scheme = clientID.split(separator: ".").reversed().joined(separator: ".")
        let redirect = "\(scheme):/oauthredirect"
        let state = UUID().uuidString
        var random = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, random.count, &random) == errSecSuccess else {
            callback.failed(message: "Could not start a secure sign-in session.")
            return
        }
        let verifier = base64URL(Data(random))
        let challenge = base64URL(Data(SHA256.hash(data: Data(verifier.utf8))))
        var url = URLComponents(string: "https://accounts.google.com/o/oauth2/v2/auth")!
        url.queryItems = [
            .init(name: "client_id", value: clientID), .init(name: "response_type", value: "code"),
            .init(name: "redirect_uri", value: redirect), .init(name: "scope", value: scopes.joined(separator: " ")),
            .init(name: "state", value: state), .init(name: "code_challenge", value: challenge),
            .init(name: "code_challenge_method", value: "S256"), .init(name: "prompt", value: "select_account")
        ]
        let flow = ASWebAuthenticationSession(url: url.url!, callbackURLScheme: scheme) { [weak self] returnedURL, error in
            self?.anchor = nil
            self?.session = nil
            guard error == nil, let returnedURL,
                  let result = URLComponents(url: returnedURL, resolvingAgainstBaseURL: false),
                  result.scheme == scheme, result.host == nil, result.path == "/oauthredirect",
                  result.queryItems?.first(where: { $0.name == "state" })?.value == state,
                  let code = result.queryItems?.first(where: { $0.name == "code" })?.value else {
                callback.failed(message: "Google sign-in was cancelled or the response could not be verified.")
                return
            }
            Task { @MainActor in
                do {
                    let tokens = try await Self.exchange(code, verifier: verifier, redirect: redirect, clientID: clientID)
                    callback.granted(accessToken: tokens.access_token,
                                     scopes: tokens.scope.split(separator: " ").map(String.init),
                                     expiresIn: tokens.expires_in)
                } catch {
                    callback.failed(message: "Google could not complete sign-in. Please try again.")
                }
            }
        }
        flow.presentationContextProvider = self
        anchor = window
        session = flow
        if !flow.start() {
            anchor = nil
            session = nil
            callback.failed(message: "Could not open the system Google sign-in window.")
        }
    }

    private struct Tokens: Decodable {
        let access_token: String
        let expires_in: Int64
        let scope: String
    }

    private static func exchange(_ code: String, verifier: String, redirect: String, clientID: String) async throws -> Tokens {
        var request = URLRequest(url: URL(string: "https://oauth2.googleapis.com/token")!)
        request.httpMethod = "POST"
        request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        var form = URLComponents()
        form.queryItems = ["grant_type": "authorization_code", "code": code, "code_verifier": verifier,
                           "redirect_uri": redirect, "client_id": clientID].map { URLQueryItem(name: $0.key, value: $0.value) }
        request.httpBody = Data(form.percentEncodedQuery!.replacingOccurrences(of: "+", with: "%2B").utf8)
        let client = URLSession(configuration: .ephemeral)
        defer { client.finishTasksAndInvalidate() }
        let (data, response) = try await client.data(for: request)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.userAuthenticationRequired) }
        return try JSONDecoder().decode(Tokens.self, from: data)
    }
}
