import UIKit
import GroundZeroCore

/// AI provider + keys + model updater + voice/sound preferences.
final class SettingsViewController: UIViewController {
    private let settings: AppSettings
    private let echo: EchoService
    private let primary: UIColor
    var floorRadius: Double
    var onSave: ((Double) -> Void)?

    private let providerControl = UISegmentedControl(items: AiProvider.allCases.map(\.label))
    private let keyField = UITextField()
    private let modelButton = UIButton(type: .system)
    private let refreshButton = UIButton(type: .system)
    private let voiceSwitch = UISwitch(), premiumSwitch = UISwitch(), sfxSwitch = UISwitch(), humSwitch = UISwitch()
    private let sizeControl = UISegmentedControl(items: ["0.5m", "0.75m", "1m", "1.5m"])
    private let sizes = [0.5, 0.75, 1.0, 1.5]
    private var provider: AiProvider
    private var selectedModel = "auto"

    init(settings: AppSettings, echo: EchoService, floorRadius: Double, primary: UIColor) {
        self.settings = settings
        self.echo = echo
        self.floorRadius = floorRadius
        self.primary = primary
        provider = settings.provider
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(hex: 0x05080C)
        overrideUserInterfaceStyle = .dark
        view.tintColor = primary

        let title = label("⚙ GROUNDZERO SETTINGS", 16)
        keyField.isSecureTextEntry = true
        keyField.borderStyle = .roundedRect
        keyField.placeholder = "API key"
        keyField.autocapitalizationType = .none
        keyField.autocorrectionType = .no
        modelButton.showsMenuAsPrimaryAction = true
        modelButton.contentHorizontalAlignment = .leading
        refreshButton.setTitle("⟳ REFRESH MODEL LIST", for: .normal)
        refreshButton.addTarget(self, action: #selector(refreshModels), for: .touchUpInside)
        providerControl.selectedSegmentIndex = AiProvider.allCases.firstIndex(of: provider) ?? 0
        providerControl.addTarget(self, action: #selector(providerChanged), for: .valueChanged)

        voiceSwitch.isOn = settings.voiceEnabled
        premiumSwitch.isOn = settings.premiumVoice
        sfxSwitch.isOn = settings.soundsEnabled
        humSwitch.isOn = settings.humEnabled
        sizeControl.selectedSegmentIndex = sizes.firstIndex { abs($0 - floorRadius) < 1e-3 } ?? 3

        let save = UIButton(type: .system)
        save.setTitle("SAVE", for: .normal)
        save.titleLabel?.font = .monospacedSystemFont(ofSize: 15, weight: .bold)
        save.addTarget(self, action: #selector(saveTapped), for: .touchUpInside)
        let cancel = UIButton(type: .system)
        cancel.setTitle("CANCEL", for: .normal)
        cancel.addTarget(self, action: #selector(cancelTapped), for: .touchUpInside)

        let stack = UIStackView(arrangedSubviews: [
            title,
            label("AI PROVIDER", 11), providerControl,
            label("API KEY (stored in the iOS Keychain)", 11), keyField,
            label("MODEL (Auto = newest, kept up to date)", 11), modelButton, refreshButton,
            label("VOICE & SOUND", 11),
            row("ECHO voice + spoken directions", voiceSwitch),
            row("Premium neural voice (OpenAI key)", premiumSwitch),
            row("Sound effects", sfxSwitch),
            row("Ambient hologram hum", humSwitch),
            label("PROJECTION RADIUS", 11), sizeControl,
            footnote(), privacyButton(),
            UIStackView(arrangedSubviews: [cancel, save]),
        ])
        stack.axis = .vertical
        stack.spacing = 12
        (stack.arrangedSubviews.last as? UIStackView)?.distribution = .fillEqually
        let scroll = UIScrollView()
        scroll.translatesAutoresizingMaskIntoConstraints = false
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(scroll)
        scroll.addSubview(stack)
        NSLayoutConstraint.activate([
            scroll.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
            scroll.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            scroll.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            scroll.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            stack.topAnchor.constraint(equalTo: scroll.contentLayoutGuide.topAnchor, constant: 20),
            stack.bottomAnchor.constraint(equalTo: scroll.contentLayoutGuide.bottomAnchor, constant: -30),
            stack.leadingAnchor.constraint(equalTo: scroll.frameLayoutGuide.leadingAnchor, constant: 20),
            stack.trailingAnchor.constraint(equalTo: scroll.frameLayoutGuide.trailingAnchor, constant: -20),
        ])
        loadProvider(provider)
    }

    private func label(_ t: String, _ size: CGFloat) -> UILabel {
        let l = UILabel()
        l.text = t
        l.font = .monospacedSystemFont(ofSize: size, weight: .bold)
        l.textColor = primary
        l.numberOfLines = 0
        return l
    }

    private func row(_ t: String, _ sw: UISwitch) -> UIView {
        let l = UILabel()
        l.text = t
        l.textColor = .white
        l.font = .systemFont(ofSize: 14)
        l.numberOfLines = 0
        let r = UIStackView(arrangedSubviews: [l, sw])
        r.alignment = .center
        return r
    }

    private func privacyButton() -> UIButton {
        let b = UIButton(type: .system)
        b.setTitle("PRIVACY POLICY ›", for: .normal)
        b.titleLabel?.font = .monospacedSystemFont(ofSize: 12, weight: .bold)
        b.contentHorizontalAlignment = .leading
        b.addAction(UIAction { _ in
            if let url = URL(string: "https://github.com/AaronGrace978/GroundZero/blob/main/PRIVACY.md") { UIApplication.shared.open(url) }
        }, for: .touchUpInside)
        return b
    }

    private func footnote() -> UILabel {
        let l = UILabel()
        l.text = "Keys are sent only to the provider you choose. Map data © OpenStreetMap contributors; search by Nominatim; walking routes by OSRM."
        l.font = .systemFont(ofSize: 11)
        l.textColor = UIColor(white: 1, alpha: 0.6)
        l.numberOfLines = 0
        return l
    }

    private func loadProvider(_ p: AiProvider) {
        provider = p
        keyField.text = settings.apiKey(p)
        selectedModel = settings.model(p)
        rebuildModelMenu()
    }

    private func rebuildModelMenu() {
        let models = settings.cachedModels(provider)
        let autoTitle = "Auto · \(ModelCatalog.pickDefault(provider, models))"
        var actions = [UIAction(title: autoTitle, state: selectedModel == "auto" ? .on : .off) { [weak self] _ in
            self?.selectedModel = "auto"; self?.rebuildModelMenu()
        }]
        actions += models.map { m in
            UIAction(title: m.id, state: selectedModel == m.id ? .on : .off) { [weak self] _ in
                self?.selectedModel = m.id; self?.rebuildModelMenu()
            }
        }
        modelButton.menu = UIMenu(title: "Model", children: actions)
        modelButton.setTitle("▾ " + (selectedModel == "auto" ? autoTitle : selectedModel), for: .normal)
    }

    @objc private func providerChanged() {
        settings.setApiKey(provider, keyField.text ?? "")
        settings.setModel(provider, selectedModel)
        loadProvider(AiProvider.allCases[providerControl.selectedSegmentIndex])
    }

    @objc private func refreshModels() {
        settings.setApiKey(provider, keyField.text ?? "")
        refreshButton.setTitle("⟳ UPDATING…", for: .normal)
        let p = provider
        Task { @MainActor in
            do {
                let models = try await echo.refreshModels(p, force: true)
                refreshButton.setTitle("⟳ \(models.count) MODELS · UPDATED", for: .normal)
            } catch {
                refreshButton.setTitle("⟳ FAILED: \(error.localizedDescription.prefix(50))", for: .normal)
            }
            if p == provider { rebuildModelMenu() }
        }
    }

    @objc private func saveTapped() {
        settings.setApiKey(provider, keyField.text ?? "")
        settings.provider = provider
        settings.setModel(provider, selectedModel)
        settings.voiceEnabled = voiceSwitch.isOn
        settings.premiumVoice = premiumSwitch.isOn
        settings.soundsEnabled = sfxSwitch.isOn
        settings.humEnabled = humSwitch.isOn
        onSave?(sizes[max(0, sizeControl.selectedSegmentIndex)])
        dismiss(animated: true)
    }

    @objc private func cancelTapped() { dismiss(animated: true) }
}
