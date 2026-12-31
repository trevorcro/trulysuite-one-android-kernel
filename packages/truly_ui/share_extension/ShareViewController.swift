// One of our apps in the iPhone's Share sheet, for every app that takes a link
// (Surf and Float Browser, 2026-12-29; A Truly Suite Launcher, 2026-12-31). It
// shows nothing of its own: what was shared opens the app at
// <scheme>://share?text=<the link or words>, or ?name=<a file's name>, where
// OwnLinks hears it. No App Group: that fits in the address.
//
// Each app's extensions/ShareLink/Info.plist says:
//   TrulyShareScheme   the app's scheme (CFBundleURLTypes in its own)
//   TrulyShareRefused  what to tell the person when iOS does not open the app
//   TrulyShareCopies   true: the link is copied then
//   TrulyShareFiles    true: a file is taken, by its name alone
//
// iOS gives a Share Extension no promised way to open its app. It is asked
// through the responder chain, as receive_sharing_intent does for Truly One.
import UIKit
import UniformTypeIdentifiers

final class ShareViewController: UIViewController {
  private var started = false

  private func setting(_ key: String) -> Any? {
    Bundle.main.object(forInfoDictionaryKey: key)
  }

  override func viewDidAppear(_ animated: Bool) {
    super.viewDidAppear(animated)
    guard !started else { return }
    started = true
    Task { @MainActor in
      if let text = await self.sharedText() {
        self.openApp(with: URLQueryItem(name: "text", value: text))
      } else if self.setting("TrulyShareFiles") as? Bool == true,
        let name = await self.fileName()
      {
        self.openApp(with: URLQueryItem(name: "name", value: name))
      } else {
        self.say("There is no link in what was shared.")
      }
    }
  }

  private var items: [NSExtensionItem] {
    extensionContext?.inputItems.compactMap { $0 as? NSExtensionItem } ?? []
  }

  private var providers: [NSItemProvider] { items.flatMap { $0.attachments ?? [] } }

  /// The link shared, else the words (YouTube shares either).
  @MainActor
  private func sharedText() async -> String? {
    for provider in providers
    where provider.hasItemConformingToTypeIdentifier(UTType.url.identifier) {
      let item = try? await provider.loadItem(forTypeIdentifier: UTType.url.identifier)
      if let url = item as? URL, !url.isFileURL { return url.absoluteString }
    }
    for provider in providers
    where provider.hasItemConformingToTypeIdentifier(UTType.plainText.identifier) {
      let item = try? await provider.loadItem(forTypeIdentifier: UTType.plainText.identifier)
      if let words = item as? String, !words.isEmpty { return words }
    }
    return items.compactMap { $0.attributedContentText?.string }.first { !$0.isEmpty }
  }

  /// A shared file's name; the file itself is not read.
  @MainActor
  private func fileName() async -> String? {
    for provider in providers
    where provider.hasItemConformingToTypeIdentifier(UTType.fileURL.identifier) {
      let item = try? await provider.loadItem(forTypeIdentifier: UTType.fileURL.identifier)
      if let url = item as? URL { return url.lastPathComponent }
    }
    return providers.compactMap { $0.suggestedName }.first { !$0.isEmpty }
  }

  @MainActor
  private func openApp(with item: URLQueryItem) {
    var link = URLComponents()
    link.scheme = setting("TrulyShareScheme") as? String
    link.host = "share"
    link.queryItems = [item]
    // URLComponents leaves "+" as it is, which Dart reads as a space.
    link.percentEncodedQuery = link.percentEncodedQuery?
      .replacingOccurrences(of: "+", with: "%2B")
    var responder: UIResponder? = self
    while let now = responder {
      if let application = now as? UIApplication, let url = link.url {
        application.open(url, options: [:]) { opened in
          if opened { self.finish() } else { self.refused(item.value) }
        }
        return
      }
      responder = now.next
    }
    refused(item.value)
  }

  @MainActor
  private func refused(_ text: String?) {
    if setting("TrulyShareCopies") as? Bool == true { UIPasteboard.general.string = text }
    say(setting("TrulyShareRefused") as? String ?? "The app could not be opened.")
  }

  @MainActor
  private func say(_ words: String) {
    let alert = UIAlertController(
      title: setting("CFBundleDisplayName") as? String, message: words, preferredStyle: .alert)
    alert.addAction(UIAlertAction(title: "OK", style: .default) { _ in self.finish() })
    present(alert, animated: true)
  }

  private func finish() {
    extensionContext?.completeRequest(returningItems: nil)
  }
}
