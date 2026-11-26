#include "runtime/deck_input_hub.h"
#include "runtime/deck_desktop_input_bridge.h"
#include "runtime/deck_window_controller.h"
#include "deck_layout.h"
#include "deck_gamepad.h"
#include "polaris_game_fixture.h"
#include "backend/deck_backend_interfaces.h"
#include "backend/deck_live_read_only_state.h"
#include "runtime/deck_moonlight_launcher.h"
#include "runtime/deck_steam_shortcuts.h"
#include "runtime/deck_app_shortcuts.h"
#include "runtime/deck_game_tools.h"
#include "runtime/deck_game_shortcuts.h"
#include "runtime/deck_native_session.h"
#include "runtime/deck_rumble.h"
#include "runtime/deck_sleep_monitor.h"
#include "runtime/deck_updates.h"
#include "runtime/deck_play_settings.h"
#include "runtime/deck_display_capabilities.h"
#include "runtime/deck_pairing_controller.h"
#include "runtime/deck_host_discovery.h"
#include "runtime/deck_host_wake.h"
#include "runtime/deck_library_controller.h"
#include "runtime/deck_library_artwork.h"
#include "runtime/deck_artwork_tint.h"
#include "stream/deck_gamestream_session_builder.h"
#include "stream/deck_stream_media_adapters.h"
#ifdef NOVA_DECK_VULKAN_STREAM
#include "runtime/deck_vulkan_session_view.h"
#endif

#include <QClipboard>
#include <QSocketNotifier>
#include <QCoreApplication>
#include <QDebug>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <chrono>
#include <filesystem>
#include <iostream>
#include <memory>
#include <optional>
#include <QElapsedTimer>
#include <QEventLoop>
#include <QGuiApplication>
#include <QThread>
#include <QTimer>
#include <QImage>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <QKeyEvent>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickWindow>
#include <QSGRendererInterface>
#include <EGL/egl.h>
#include <qqml.h>
#include <QObject>
#include <QString>
#include <QStringList>
#include <QTextStream>
#include <QTimer>
#include <QVariantList>
#include <QVariantMap>
#include <algorithm>
#include <cerrno>
#include <cstring>
#include <string>

#include <string_view>
#include <utility>

#ifdef __linux__
#include <fcntl.h>
#include <linux/joystick.h>
#include <unistd.h>
#endif

namespace {
using QtDeckGamepadBridge = nova::deck::runtime::DeckInputHub;

class QtLocalClipboardBridge final : public QObject {
    Q_OBJECT
public:
    using QObject::QObject;

    Q_INVOKABLE bool copyPreviewText(const QString& text) {
        if (text.isEmpty()) {
            return false;
        }
        QClipboard* clipboard = QGuiApplication::clipboard();
        if (clipboard == nullptr) {
            return false;
        }
        clipboard->setText(text, QClipboard::Clipboard);
        return clipboard->text(QClipboard::Clipboard) == text;
    }
};

// The line beside Sleep Host and Wake PC. QML asks once, when the System menu that shows it
// opens. The library refresh pauses while that menu is open, so the selected PC's answer
// counts only while its own refresh began within one automatic refresh interval, on the same
// monotonic clock that stamped it. Never asleep, never streaming.
class QtHostPresenceBridge final : public QObject {
    Q_OBJECT
public:
    explicit QtHostPresenceBridge(const nova::deck::runtime::DeckLibraryController& library, QObject* parent = nullptr)
        : QObject(parent), library_(library) {}
    void setMaxAge(const std::chrono::milliseconds maxAge) { maxAge_ = maxAge; }

    // "available", "gameRunning", "offline" or "unknown" for the PC the menu is showing.
    Q_INVOKABLE QString presence(const QString& hostId) const {
        using nova::deck::backend::DeckHostPresence;
        switch (nova::deck::backend::selectedHostPresence(library_.snapshot(), hostId.toStdString(),
                    std::chrono::steady_clock::now(), maxAge_)) {
        case DeckHostPresence::Available: return QStringLiteral("available");
        case DeckHostPresence::GameRunning: return QStringLiteral("gameRunning");
        case DeckHostPresence::Offline: return QStringLiteral("offline");
        case DeckHostPresence::Unknown: break;
        }
        return QStringLiteral("unknown");
    }

private:
    const nova::deck::runtime::DeckLibraryController& library_;
    std::chrono::milliseconds maxAge_{0}; // Zero until a standalone refresh interval is configured.
};


class QtBackendPreviewBridge final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap lastPreflightPreview READ lastPreflightPreview NOTIFY lastPreflightPreviewChanged)
    Q_PROPERTY(QVariantMap lastDiagnosticsPreview READ lastDiagnosticsPreview NOTIFY lastDiagnosticsPreviewChanged)
public:
    explicit QtBackendPreviewBridge(QObject* parent = nullptr)
        : QObject(parent), labGate_(nova::deck::backend::DeckLabGate::forMode(nova::deck::backend::DeckLabGateMode::Disabled)) {
        lastPreflightPreview_ = emptyPreflightModel();
        lastDiagnosticsPreview_ = emptyDiagnosticsModel();
    }

    void seedFixtureHost(std::string id, std::string displayName) {
        if (id.empty()) {
            return;
        }
        credentialStore_.upsertMetadata(nova::deck::backend::DeckCredentialMetadata{
            .hostId = id,
            .paired = false,
        });
        hostRepository_.upsertFixtureHost(std::move(id), std::move(displayName));
    }

    void seedReadOnlyHostSummary(nova::deck::backend::DeckHostSummary host) {
        if (host.id.empty()) {
            return;
        }
        credentialStore_.upsertMetadata(nova::deck::backend::DeckCredentialMetadata{
            .hostId = host.id,
            .paired = false,
        });
        hostRepository_.upsertSanitizedHostSummary(std::move(host));
    }

    [[nodiscard]] QVariantMap lastPreflightPreview() const {
        return lastPreflightPreview_;
    }

    [[nodiscard]] QVariantMap lastDiagnosticsPreview() const {
        return lastDiagnosticsPreview_;
    }

    Q_INVOKABLE QVariantMap requestBackendPreflightPreview(const QVariantMap& launchIntentPreview) {
        const auto preview = nova::deck::backend::requestDeckBackendPreflightPreview(
            hostRepository_,
            credentialStore_,
            preflightService_,
            coordinator_,
            labGate_,
            requestFrom(launchIntentPreview));
        lastPreflightPreview_ = toPreflightModel(preview);
        emit lastPreflightPreviewChanged();
        return lastPreflightPreview_;
    }

    Q_INVOKABLE QVariantMap requestBackendDiagnosticsPreview(const QVariantMap& launchIntentPreview) {
        const auto preview = nova::deck::backend::requestDeckBackendDiagnosticsPreview(
            hostRepository_,
            credentialStore_,
            preflightService_,
            coordinator_,
            diagnostics_,
            labGate_,
            requestFrom(launchIntentPreview));
        lastDiagnosticsPreview_ = toDiagnosticsModel(preview);
        emit lastDiagnosticsPreviewChanged();
        return lastDiagnosticsPreview_;
    }

signals:
    void lastPreflightPreviewChanged();
    void lastDiagnosticsPreviewChanged();

private:
    static nova::deck::backend::DeckPublicBackendPreviewRequest requestFrom(const QVariantMap& launchIntentPreview) {
        return nova::deck::backend::DeckPublicBackendPreviewRequest{
            .hostId = launchIntentPreview.value(QStringLiteral("hostId")).toString().toStdString(),
            .gameId = launchIntentPreview.value(QStringLiteral("gameId")).toString().toStdString(),
            .profileId = launchIntentPreview.value(QStringLiteral("streamProfileId")).toString().toStdString(),
        };
    }

    static QVariantMap emptyPreflightModel() {
        QVariantMap model;
        model.insert("statusCode", QStringLiteral("backend-preflight-not-requested"));
        model.insert("approved", false);
        model.insert("blockerCodes", QVariantList{});
        model.insert("launchDryRunAllowed", false);
        model.insert("streamAllowed", false);
        model.insert("backendPowerStarted", false);
        model.insert("publicCopy", QStringLiteral("Backend preflight preview has not been requested."));
        return model;
    }

    static QVariantMap emptyDiagnosticsModel() {
        QVariantMap model;
        model.insert("statusCode", QStringLiteral("backend-diagnostics-not-requested"));
        model.insert("privacyCode", QStringLiteral("redacted-public-dto"));
        model.insert("copyText", QStringLiteral("Backend diagnostics preview has not been requested."));
        return model;
    }

    static QVariantMap toPreflightModel(const nova::deck::backend::DeckPublicPreflightPreview& preview) {
        QVariantList blockerCodes;
        for (const auto& code : preview.blockerCodes) {
            blockerCodes.append(QString::fromStdString(code));
        }

        QVariantMap model;
        model.insert("statusCode", QString::fromStdString(preview.statusCode));
        model.insert("approved", preview.approved);
        model.insert("blockerCodes", blockerCodes);
        model.insert("launchDryRunAllowed", preview.launchDryRunAllowed);
        model.insert("streamAllowed", preview.streamAllowed);
        model.insert("backendPowerStarted", preview.backendPowerStarted);
        model.insert("publicCopy", QString::fromStdString(preview.publicCopy));
        return model;
    }

    static QVariantMap toDiagnosticsModel(const nova::deck::backend::DeckPublicDiagnosticsPreview& preview) {
        QVariantMap model;
        model.insert("statusCode", QString::fromStdString(preview.statusCode));
        model.insert("privacyCode", QString::fromStdString(preview.privacyCode));
        model.insert("copyText", QString::fromStdString(preview.copyText));
        return model;
    }

    nova::deck::backend::DeckFakeHostRepository hostRepository_;
    nova::deck::backend::DeckCredentialStore credentialStore_;
    nova::deck::backend::DeckLaunchPreflightService preflightService_;
    nova::deck::backend::DeckStreamSessionCoordinator coordinator_;
    nova::deck::backend::DeckDiagnosticsModel diagnostics_;
    nova::deck::backend::DeckLabGate labGate_;
    QVariantMap lastPreflightPreview_{};
    QVariantMap lastDiagnosticsPreview_{};
};

/**
 * Hands the highlighted game to Moonlight-Qt. Only exists on the live route,
 * because the host UUID and the exact app name come from the identity
 * Moonlight already holds. Two presses launch: the first arms the request for
 * a few seconds and says so, the second within that window starts Moonlight.
 * While Moonlight runs, Polaris is asked for the session truth on a slow
 * timer, off the GUI thread. Nothing here blocks the shell.
 */
class QtMoonlightHandoffBridge final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap state READ state NOTIFY stateChanged)

public:
    QtMoonlightHandoffBridge(
        std::optional<nova::deck::identity::DeckMoonlightIdentity> identity,
        std::optional<nova::deck::backend::DeckLiveHostLibrarySnapshot> snapshot,
        QObject* parent = nullptr)
        : QObject(parent)
        , identity_(std::move(identity))
        , snapshot_(std::move(snapshot)) {
        if (identity_ && snapshot_) {
            install_ = nova::deck::runtime::detectMoonlightInstall();
        }
        armTimer_.setSingleShot(true);
        armTimer_.setInterval(kArmWindowMs);
        QObject::connect(&armTimer_, &QTimer::timeout, this, [this]() {
            armedKey_.clear();
            statusCopy_ = QStringLiteral("Launch review expired. Choose Play in Moonlight to review again.");
            emit stateChanged();
        });
        sessionTruthTimer_.setInterval(5000);
        QObject::connect(&sessionTruthTimer_, &QTimer::timeout, this, &QtMoonlightHandoffBridge::refreshSessionTruth);
        QObject::connect(&session_, &nova::deck::runtime::DeckMoonlightHandoffSession::outcomeChanged, this, &QtMoonlightHandoffBridge::onOutcomeChanged);
        QObject::connect(qApp, &QCoreApplication::aboutToQuit, this, &QtMoonlightHandoffBridge::shutdown);
    }

    ~QtMoonlightHandoffBridge() override {
        shutdown();
        session_.disconnect(this);
    }

    [[nodiscard]] bool available() const {
        return identity_.has_value() && snapshot_.has_value() && install_.available();
    }

    [[nodiscard]] QVariantMap state() const {
        QVariantMap model;
        model.insert("available", available());
        model.insert("installLabel", QString::fromStdString(install_.label));
        model.insert("armed", armed());
        const auto& outcome = session_.outcome();
        model.insert("phase", QString::fromUtf8(nova::deck::runtime::describe(outcome.state).data()));
        model.insert("running", session_.running());
        model.insert("copy", statusCopy_.isEmpty() ? QString::fromStdString(outcome.publicCopy) : statusCopy_);
        model.insert("sessionCopy", sessionCopy_);
        model.insert("actionHint", actionHint());
        return model;
    }

    /// First press arms, second press (within the window) launches; while running, a press asks Moonlight to quit.
    Q_INVOKABLE QVariantMap activate(const QString& hostId, const QString& gameId, const QString& gameTitle) {
        if (!available()) {
            statusCopy_ = QStringLiteral("Play in Moonlight needs the live route and an installed Moonlight.");
            emit stateChanged();
            return state();
        }
        if (session_.running()) {
            const bool asked = session_.requestQuit(install_);
            statusCopy_ = asked ? QStringLiteral("Asking Moonlight to end the stream.") : QStringLiteral("Could not ask Moonlight to end the stream.");
            emit stateChanged();
            return state();
        }
        const QString key = hostId + QStringLiteral("/") + gameId;
        if (armed() && armedKey_ == key) {
            launchNow(hostId, gameTitle);
            return state();
        }
        armedKey_ = key;
        armTimer_.start();
        statusCopy_ = QStringLiteral("Review the Moonlight limits, then confirm to open \"%1\". B cancels.").arg(gameTitle);
        emit stateChanged();
        return state();
    }

    Q_INVOKABLE QVariantMap cancel() {
        if (armed()) {
            armTimer_.stop();
            armedKey_.clear();
            statusCopy_ = QStringLiteral("Launch cancelled.");
            emit stateChanged();
        }
        return state();
    }

    /// Headless proof path: launch without arming and report when Moonlight exits or the wait runs out.
    QVariantMap launchImmediately(const QString& hostId, const QString& gameTitle, const bool windowed) {
        fullscreen_ = !windowed;
        if (!available()) {
            statusCopy_ = QStringLiteral("Play in Moonlight needs the live route and an installed Moonlight.");
            emit stateChanged();
            return state();
        }
        launchNow(hostId, gameTitle);
        return state();
    }

    [[nodiscard]] bool running() const {
        return session_.running();
    }

    [[nodiscard]] bool launched() const {
        return launched_;
    }

    [[nodiscard]] QString outputTailForBackendOnly() const {
        return QString::fromStdString(session_.outcome().outputTailForBackendOnly);
    }

    /// Which Moonlight was found and which display values were set but not forwarded to it.
    [[nodiscard]] QString launcherNotesForBackendOnly() const {
        QStringList notes{QString::fromStdString(install_.label)};
        for (const auto& skipped : install_.forwardedEnvironment.skipped) {
            notes << QString::fromStdString(skipped);
        }
        return notes.join(QStringLiteral("; "));
    }

signals:
    void stateChanged();

private:
    static constexpr int kArmWindowMs = 60000;

    [[nodiscard]] bool armed() const {
        return !armedKey_.isEmpty() && armTimer_.isActive();
    }

    [[nodiscard]] QString actionHint() const {
        if (!available()) {
            return QStringLiteral("A = Copy safe launch plan · no stream power enabled");
        }
        if (session_.running()) {
            return QStringLiteral("A = Ask Moonlight to end the stream");
        }
        if (armed()) {
            return QStringLiteral("A again = Open in Moonlight now · B = cancel");
        }
        return QStringLiteral("A = Play in Moonlight (press twice)");
    }

    void launchNow(const QString& hostId, const QString& gameTitle) {
        armTimer_.stop();
        armedKey_.clear();
        const auto* host = identity_->hostById(hostId.toStdString());
        if (host == nullptr) {
            statusCopy_ = QStringLiteral("Moonlight does not know this host yet.");
            emit stateChanged();
            return;
        }
        nova::deck::runtime::DeckMoonlightLaunchRequest request;
        request.hostSelector = host->stableId();
        request.appName = gameTitle.toStdString();
        request.fullscreen = fullscreen_;
        const auto plan = nova::deck::runtime::buildMoonlightStreamArgv(install_, request);
        if (!plan.valid) {
            statusCopy_ = QString::fromStdString(plan.reason);
            emit stateChanged();
            return;
        }
        statusCopy_.clear();
        sessionCopy_.clear();
        activeHostId_ = hostId;
        activeHttpsPort_ = 0;
        for (const auto& probe : snapshot_->probes) {
            if (probe.hostId == hostId.toStdString()) {
                activeHttpsPort_ = probe.resolvedHttpsPort;
            }
        }
        if (session_.launch(plan, request)) {
            launched_ = true;
        }
        emit stateChanged();
    }

    void onOutcomeChanged() {
        using nova::deck::runtime::DeckMoonlightHandoffState;
        const auto state = session_.outcome().state;
        if (state == DeckMoonlightHandoffState::Running && !sessionTruthTimer_.isActive()) {
            sessionTruthTimer_.start();
            refreshSessionTruth();
        }
        if (state == DeckMoonlightHandoffState::Exited || state == DeckMoonlightHandoffState::FailedToStart) {
            sessionTruthTimer_.stop();
            sessionCopy_.clear();
            statusCopy_.clear();
            if (const auto windows = QGuiApplication::allWindows(); !windows.isEmpty()) {
                windows.front()->requestActivate();
            }
        }
        emit stateChanged();
    }

    /// One poll in flight at a time, on its own thread; the answer is applied back on this thread.
    void refreshSessionTruth() {
        if (pollInFlight_ || !session_.running() || !identity_) {
            return;
        }
        const auto* host = identity_->hostById(activeHostId_.toStdString());
        if (host == nullptr || !host->hasServerCertificate()) {
            return;
        }
        pollInFlight_ = true;
        const auto identity = *identity_;
        const auto record = *host;
        const int port = activeHttpsPort_ > 0 ? activeHttpsPort_ : nova::deck::identity::polarisHttpsPortForMoonlightHttpPort(record.preferredHttpPort());
        auto* worker = QThread::create([this, identity, record, port]() {
            const auto client = nova::deck::backend::polarisClientForHost(identity, record, port, std::chrono::milliseconds(1500));
            const auto status = client.fetchSessionStatus();
            QString copy;
            if (!status.ok()) {
                copy = QStringLiteral("Host session: not answering right now.");
            } else if (status.value->streamingActive) {
                copy = QStringLiteral("Host session: streaming %1 · %2")
                    .arg(QString::fromStdString(status.value->game.empty() ? std::string{"an app"} : status.value->game))
                    .arg(status.value->ownedByClient ? QStringLiteral("owned by this device") : QStringLiteral("owned by another device"));
            } else {
                copy = QStringLiteral("Host session: idle (%1)").arg(QString::fromStdString(status.value->state));
            }
            QMetaObject::invokeMethod(this, [this, copy]() {
                pollInFlight_ = false;
                if (session_.running() && sessionCopy_ != copy) {
                    sessionCopy_ = copy;
                    emit stateChanged();
                }
            }, Qt::QueuedConnection);
        });
        QObject::connect(worker, &QThread::finished, worker, &QObject::deleteLater);
        worker->start();
    }

    void shutdown() {
        sessionTruthTimer_.stop();
        armTimer_.stop();
        session_.terminate();
    }

    std::optional<nova::deck::identity::DeckMoonlightIdentity> identity_;
    std::optional<nova::deck::backend::DeckLiveHostLibrarySnapshot> snapshot_;
    nova::deck::runtime::DeckMoonlightInstall install_;
    QTimer sessionTruthTimer_;
    QTimer armTimer_;
    QString armedKey_;
    QString activeHostId_;
    int activeHttpsPort_ = 0;
    QString statusCopy_;
    QString sessionCopy_;
    bool fullscreen_ = true;
    bool launched_ = false;
    bool pollInFlight_ = false;
    nova::deck::runtime::DeckMoonlightHandoffSession session_;  ///< last: destroyed first, its signals disconnected in ~bridge
};

class QtPreviewLifecycleBridge final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap lastReport READ lastReport NOTIFY lastReportChanged)
    Q_PROPERTY(QVariantMap operatorAuthorization READ operatorAuthorization NOTIFY operatorAuthorizationChanged)
public:
    explicit QtPreviewLifecycleBridge(
        nova::deck::stream::DeckGuardedPreviewLifecycleGate& lifecycleGate,
        QObject* parent = nullptr)
        : QObject(parent), lifecycleGate_(lifecycleGate) {
        lastReportModel_ = toLifecycleReportModel(lifecycleGate_.lastReport());
    }

    [[nodiscard]] QVariantMap lastReport() const {
        return lastReportModel_;
    }

    [[nodiscard]] QVariantMap operatorAuthorization() const {
        return toOperatorAuthorizationModel(operatorPolicy_.snapshot());
    }

    Q_INVOKABLE QVariantMap authorizeOperatorDryRun() {
        operatorPolicy_.authorizeDryRun("deck-local-dry-run-operator-approved");
        emit operatorAuthorizationChanged();
        return operatorAuthorization();
    }

    Q_INVOKABLE QVariantMap authorizeOperatorStart() {
        operatorPolicy_.authorizeStart("deck-local-start-operator-approved");
        emit operatorAuthorizationChanged();
        return operatorAuthorization();
    }

    Q_INVOKABLE QVariantMap armNoNetworkPreview(const QVariantMap& launchIntentPreview) {
        const auto report = lifecycleGate_.armNoNetwork(nova::deck::stream::DeckStreamRequest{
            .hostId = launchIntentPreview.value(QStringLiteral("hostId")).toString().toStdString(),
            .gameId = launchIntentPreview.value(QStringLiteral("gameId")).toString().toStdString(),
            .width = 1280,
            .height = 800,
            .fps = 60,
            .bitrateKbps = 20000,
        });
        return updateLastReport(report, launchIntentPreview);
    }

    Q_INVOKABLE QVariantMap requestGuardedHostNetworkStart(const QVariantMap& launchIntentPreview) {
        return updateLastReport(lifecycleGate_.requestGuardedHostNetworkStart(), launchIntentPreview);
    }

    Q_INVOKABLE QVariantMap requestOperatorAuthorizedDryRun(const QVariantMap& launchIntentPreview) {
        return updateLastReport(
            lifecycleGate_.requestOperatorAuthorizedDryRun(operatorPolicy_.snapshot()),
            launchIntentPreview);
    }

    Q_INVOKABLE QVariantMap requestHostStartDryRunPreflight(const QVariantMap& launchIntentPreview) {
        const auto report = lifecycleGate_.requestHostStartDryRunPreflight(
            operatorPolicy_.snapshot(),
            nova::deck::stream::DeckStreamRequest{
                .hostId = launchIntentPreview.value(QStringLiteral("hostId")).toString().toStdString(),
                .gameId = launchIntentPreview.value(QStringLiteral("gameId")).toString().toStdString(),
                .width = 1280,
                .height = 800,
                .fps = 60,
                .bitrateKbps = 20000,
            });
        return updateLastReport(report, launchIntentPreview);
    }

    Q_INVOKABLE QVariantMap requestOperatorAuthorizedHostNetworkStart(const QVariantMap& launchIntentPreview) {
        return updateLastReport(
            lifecycleGate_.requestOperatorAuthorizedHostNetworkStart(operatorPolicy_.snapshot()),
            launchIntentPreview);
    }

    Q_INVOKABLE QVariantMap stopPreview() {
        return updateLastReport(lifecycleGate_.stop());
    }

    static QString lifecycleStateLabel(const nova::deck::stream::DeckStreamSessionState state) {
        using nova::deck::stream::DeckStreamSessionState;
        switch (state) {
        case DeckStreamSessionState::Idle:
            return QStringLiteral("idle");
        case DeckStreamSessionState::Preparing:
            return QStringLiteral("preparing");
        case DeckStreamSessionState::Starting:
            return QStringLiteral("starting");
        case DeckStreamSessionState::Active:
            return QStringLiteral("active");
        case DeckStreamSessionState::Stopping:
            return QStringLiteral("stopping");
        case DeckStreamSessionState::Stopped:
            return QStringLiteral("stopped");
        case DeckStreamSessionState::Cancelled:
            return QStringLiteral("cancelled");
        case DeckStreamSessionState::Failed:
            return QStringLiteral("failed");
        }
        return QStringLiteral("unknown");
    }

signals:
    void lastReportChanged();
    void operatorAuthorizationChanged();

private:
    static QString requestSummaryForReport(const nova::deck::stream::DeckGuardedPreviewLifecycleReport& report) {
        if (report.hostId.empty() && report.gameId.empty()) {
            return QStringLiteral("No selected request has been armed yet.");
        }
        return QStringLiteral("host=%1 · game=%2 · %3x%4@%5 · %6 kbps · no-network")
            .arg(QString::fromStdString(report.hostId), QString::fromStdString(report.gameId))
            .arg(report.width)
            .arg(report.height)
            .arg(report.fps)
            .arg(report.bitrateKbps);
    }

    static QString operatorAuthorizationStateLabel(
        const nova::deck::stream::DeckOperatorStartAuthorizationMode mode) {
        using nova::deck::stream::DeckOperatorStartAuthorizationMode;
        switch (mode) {
        case DeckOperatorStartAuthorizationMode::Blocked:
            return QStringLiteral("blocked");
        case DeckOperatorStartAuthorizationMode::DryRunAuthorized:
            return QStringLiteral("dry-run-authorized");
        case DeckOperatorStartAuthorizationMode::StartAuthorized:
            return QStringLiteral("start-authorized");
        }
        return QStringLiteral("blocked");
    }

    static QVariantMap toOperatorAuthorizationModel(
        const nova::deck::stream::DeckOperatorStartAuthorizationSnapshot& authorization) {
        QVariantMap model;
        model.insert("state", operatorAuthorizationStateLabel(authorization.mode));
        model.insert("statusCode", QString::fromStdString(authorization.statusCode));
        model.insert("reason", QString::fromStdString(authorization.reason));
        model.insert("dryRunAuthorized", authorization.dryRunAuthorized);
        model.insert("startAuthorized", authorization.startAuthorized);
        model.insert("tokenless", authorization.tokenless);
        model.insert("networkStarted", authorization.networkStarted);
        return model;
    }

    QString displayNameForReport(
        const QVariantMap& launchIntentPreview,
        const QString& reportId,
        const QString& displayNameKey,
        const QString& fallbackKey) const {
        if (!reportId.isEmpty() && launchIntentPreview.value(fallbackKey).toString() == reportId) {
            return launchIntentPreview.value(displayNameKey).toString();
        }
        return lastReportModel_.value(displayNameKey).toString();
    }

    QVariantMap toLifecycleReportModel(
        const nova::deck::stream::DeckGuardedPreviewLifecycleReport& report,
        const QVariantMap& launchIntentPreview = QVariantMap{}) const {
        const QString hostId = QString::fromStdString(report.hostId);
        const QString gameId = QString::fromStdString(report.gameId);
        QVariantMap model;
        model.insert("state", lifecycleStateLabel(report.state));
        model.insert("statusCode", QString::fromStdString(report.statusCode));
        model.insert("reason", QString::fromStdString(report.reason));
        model.insert("hostId", hostId);
        model.insert("hostDisplayName", displayNameForReport(
            launchIntentPreview,
            hostId,
            QStringLiteral("hostDisplayName"),
            QStringLiteral("hostId")));
        model.insert("gameId", gameId);
        model.insert("gameTitle", displayNameForReport(
            launchIntentPreview,
            gameId,
            QStringLiteral("gameTitle"),
            QStringLiteral("gameId")));
        model.insert("width", report.width);
        model.insert("height", report.height);
        model.insert("fps", report.fps);
        model.insert("bitrateKbps", report.bitrateKbps);
        model.insert("requestSummary", requestSummaryForReport(report));
        model.insert("prepared", report.prepared);
        model.insert("armed", report.armed);
        model.insert("dryRunPreflightRequested", report.dryRunPreflightRequested);
        model.insert("hostStartBoundaryExplicit", report.hostStartBoundaryExplicit);
        model.insert("hostStartContractAuthorized", report.hostStartContractAuthorized);
        model.insert("operatorAuthorizationState", QString::fromStdString(report.operatorAuthorizationState));
        model.insert("networkStartAllowed", report.networkStartAllowed);
        model.insert("networkStarted", report.networkStarted);
        model.insert("transitionCount", static_cast<qulonglong>(report.transitionCount));
        return model;
    }

    QVariantMap updateLastReport(
        const nova::deck::stream::DeckGuardedPreviewLifecycleReport& report,
        const QVariantMap& launchIntentPreview = QVariantMap{}) {
        lastReportModel_ = toLifecycleReportModel(report, launchIntentPreview);
        emit lastReportChanged();
        return lastReportModel_;
    }

    nova::deck::stream::DeckGuardedPreviewLifecycleGate& lifecycleGate_;
    nova::deck::stream::DeckOperatorStartAuthorizationPolicy operatorPolicy_{};
    QVariantMap lastReportModel_{};
};

QString toQString(const std::string_view value) {
    return QString::fromUtf8(value.data(), static_cast<qsizetype>(value.size()));
}

QString toQString(const std::string& value) {
    return QString::fromStdString(value);
}

QVariantList toHostModel(const std::vector<nova::deck::DeckHostListItem>& hosts) {
    QVariantList model;
    for (const auto& host : hosts) {
        QVariantMap item;
        item.insert("id", toQString(host.id));
        item.insert("displayName", toQString(host.displayName));
        item.insert("statusLabel", toQString(host.statusLabel));
        item.insert("subtitle", QStringLiteral("Read-only snapshot host — backend-owned sanitized summary."));
        item.insert("provenanceLabel", QStringLiteral("legacy-layout-adapter"));
        item.insert("initialFocus", host.initialFocus);
        model.append(item);
    }
    return model;
}

QVariantList toHostModel(const std::vector<nova::deck::backend::DeckPublicReadOnlyHostItem>& hosts) {
    QVariantList model;
    for (const auto& host : hosts) {
        QVariantMap item;
        item.insert("id", toQString(host.id));
        item.insert("displayName", toQString(host.displayName));
        item.insert("statusLabel", toQString(host.statusLabel));
        item.insert("subtitle", toQString(host.subtitle));
        item.insert("provenanceLabel", toQString(host.provenanceLabel));
        item.insert("initialFocus", host.initialFocus);
        model.append(item);
    }
    return model;
}

QVariantMap toHostDetailModel(const nova::deck::DeckHostDetail& detail) {
    QVariantMap model;
    model.insert("id", toQString(detail.id));
    model.insert("displayName", toQString(detail.displayName));
    model.insert("statusLabel", toQString(detail.statusLabel));
    model.insert("subtitle", toQString(detail.subtitle));
    model.insert("provenanceLabel", QStringLiteral("legacy-layout-adapter"));
    return model;
}

QVariantMap toHostDetailModel(const nova::deck::backend::DeckPublicReadOnlyHostItem& detail) {
    QVariantMap model;
    model.insert("id", toQString(detail.id));
    model.insert("displayName", toQString(detail.displayName));
    model.insert("statusLabel", toQString(detail.statusLabel));
    model.insert("subtitle", toQString(detail.subtitle));
    model.insert("provenanceLabel", toQString(detail.provenanceLabel));
    return model;
}

QVariantMap toLibraryGameCardModel(const nova::deck::DeckLibraryGameCard& game) {
    QVariantMap item;
    item.insert("id", toQString(game.id));
    item.insert("title", toQString(game.title));
    item.insert("sourceRuntimeLabel", toQString(game.sourceRuntimeLabel));
    item.insert("launchModeLabel", toQString(game.launchModeLabel));
    item.insert("installedLabel", toQString(game.installedLabel));
    item.insert("initialFocus", game.initialFocus);
    return item;
}

QVariantList toLibraryGameModel(const std::vector<nova::deck::DeckLibraryGameCard>& games) {
    QVariantList model;
    for (const auto& game : games) {
        model.append(toLibraryGameCardModel(game));
    }
    return model;
}

QVariantList toLibraryGameModel(const std::vector<nova::deck::backend::DeckPublicReadOnlyGameItem>& games) {
    QVariantList model;
    for (const auto& game : games) {
        QVariantMap item;
        item.insert("id", toQString(game.id));
        item.insert("title", toQString(game.title));
        item.insert("sourceRuntimeLabel", toQString(game.sourceRuntimeLabel));
        item.insert("launchModeLabel", toQString(game.launchModeLabel));
        item.insert("installedLabel", toQString(game.installedLabel));
        item.insert("initialFocus", game.initialFocus);
        item.insert("source", toQString(game.source));
        item.insert("category", toQString(game.category));
        QStringList genres;
        for (const auto& genre : game.genres) genres.append(toQString(genre));
        item.insert("genres", genres);
        item.insert("hdrSupported", game.hdrSupported);
        item.insert("lastLaunched", QVariant::fromValue<qlonglong>(game.lastLaunched));
        QVariantMap duration;
        const auto seconds = [&](const char* key, const std::optional<std::int64_t>& value) {
            if (value) duration.insert(QString::fromLatin1(key), QVariant::fromValue<qlonglong>(*value));
        };
        seconds("playedSeconds", game.gameTime.playedSeconds);
        seconds("mainSeconds", game.gameTime.mainSeconds);
        seconds("extrasSeconds", game.gameTime.extrasSeconds);
        seconds("completionistSeconds", game.gameTime.completionistSeconds);
        duration.insert("playSource", toQString(game.gameTime.playSource));
        duration.insert("matchedName", toQString(game.gameTime.matchedName));
        item.insert("gameTime", duration);
        item.insert("spaceId", toQString(game.spaceId));
        item.insert("steamBigPicture", game.steamBigPicture);
        item.insert("spaceName", toQString(game.spaceName));
        item.insert("artworkKey", toQString(game.artworkKey));
        item.insert("logoTransform", QVariantMap{{"scale",game.logoScale},{"x",game.logoX},{"y",game.logoY}});
        QStringList launchModes;
        for (const auto& mode : game.launchPolicy.allowed) launchModes.append(toQString(mode));
        QVariantMap launchModeLabels;
        for (const auto& [mode, label] : game.launchPolicy.labels) launchModeLabels.insert(toQString(mode), toQString(label));
        item.insert("launchPolicy", QVariantMap{{"known", game.launchPolicy.known},
            {"hostDefault", toQString(game.launchPolicy.hostDefault)}, {"allowed", launchModes},
            {"followsHostDefault", game.launchPolicy.followsHostDefault}, {"defaultAvailable", game.launchPolicy.defaultAvailable},
            {"unavailableReason", toQString(game.launchPolicy.unavailableReason)}, {"labels", launchModeLabels}});
        item.insert("streamCapabilities", QVariantMap{{"valid", game.streamCapabilities.valid},
            {"h264", game.streamCapabilities.h264}, {"hevc", game.streamCapabilities.hevc},
            {"pyrowave", game.streamCapabilities.pyrowave}, {"maxFps", game.streamCapabilities.maxFps},
            {"pyrowaveUnavailableReason",QString::fromStdString(game.streamCapabilities.pyrowaveUnavailableReason)},
            {"pyrowaveUnavailableMessage",QString::fromStdString(game.streamCapabilities.pyrowaveUnavailableMessage)},
            {"manualMaximumKbps", game.streamCapabilities.manualMaximumKbps}});
        QVariantList resolutions;
        for (const auto& choice : game.displayPlanner.choices)
            resolutions.append(QVariantMap{{"width", choice.width}, {"height", choice.height},
                {"title", toQString(choice.title)}, {"detail", toQString(choice.detail)}, {"recommended", choice.recommended}, {"advanced", choice.advanced}, {"custom", choice.custom}});
        item.insert("displayPlanner", QVariantMap{{"available", game.displayPlanner.available}, {"choices", resolutions}});
        model.append(item);
    }
    return model;
}

QVariantMap toReadOnlyPreflightModel(const nova::deck::backend::DeckPublicReadOnlyPreflightState& preflight) {
    QVariantList blockerCodes;
    for (const auto& code : preflight.blockerCodes) {
        blockerCodes.append(toQString(code));
    }
    QVariantMap model;
    model.insert("statusCode", toQString(preflight.statusCode));
    model.insert("blockerCodes", blockerCodes);
    model.insert("launchDryRunAllowed", preflight.launchDryRunAllowed);
    model.insert("streamAllowed", preflight.streamAllowed);
    model.insert("backendPowerStarted", preflight.backendPowerStarted);
    model.insert("publicCopy", toQString(preflight.publicCopy));
    return model;
}

QVariantMap toReadOnlyDtoParityModel(const nova::deck::backend::DeckPublicReadOnlyDtoParity& dtoParity) {
    QVariantMap model;
    model.insert("contractId", toQString(dtoParity.contractId));
    model.insert("ownerCode", toQString(dtoParity.ownerCode));
    model.insert("privacyCode", toQString(dtoParity.privacyCode));
    model.insert("readinessCode", toQString(dtoParity.readinessCode));
    model.insert("collapsedSummary", toQString(dtoParity.collapsedSummary));
    model.insert("expandedDiagnostics", toQString(dtoParity.expandedDiagnostics));
    model.insert("artifactSummary", toQString(dtoParity.artifactSummary));
    return model;
}

QVariantMap toReadOnlyPlayerStateModel(const nova::deck::backend::DeckPublicReadOnlyPlayerState& playerState) {
    QVariantMap model;
    model.insert("title", toQString(playerState.title));
    model.insert("body", toQString(playerState.body));
    model.insert("actionLabel", toQString(playerState.actionLabel));
    model.insert("safetyLabel", toQString(playerState.safetyLabel));
    model.insert("provenanceLabel", toQString(playerState.provenanceLabel));
    model.insert("focusOrder", toQString(playerState.focusOrder));
    model.insert("focusOrderCopy", toQString(playerState.focusOrderCopy));
    return model;
}

QVariantMap toReadOnlyStateModel(const nova::deck::backend::DeckPublicReadOnlyHostLibraryState& state) {
    QVariantMap model;
    model.insert("scenarioId", toQString(state.scenarioId));
    model.insert("scenarioLabel", toQString(state.scenarioLabel));
    model.insert("sourceLabel", toQString(state.sourceLabel));
    model.insert("readOnly", state.readOnly);
    model.insert("hosts", toHostModel(state.hosts));
    model.insert("games", toLibraryGameModel(state.games));
    model.insert("preflight", toReadOnlyPreflightModel(state.preflight));
    model.insert("playerState", toReadOnlyPlayerStateModel(state.playerState));
    model.insert("dtoParity", toReadOnlyDtoParityModel(state.dtoParity));
    return model;
}

QVariantList toReadOnlyStateMatrixModel(const std::vector<nova::deck::backend::DeckPublicReadOnlyHostLibraryState>& matrix) {
    QVariantList model;
    for (const auto& state : matrix) {
        model.append(toReadOnlyStateModel(state));
    }
    return model;
}

QVariantMap toLaunchCtaModel(const nova::deck::DeckLaunchCta& launchCta) {
    QVariantMap model;
    model.insert("id", toQString(launchCta.id));
    model.insert("label", toQString(launchCta.label));
    model.insert("helpText", toQString(launchCta.helpText));
    model.insert("previewStateLabel", toQString(launchCta.previewStateLabel));
    model.insert("previewText", toQString(launchCta.previewText));
    model.insert("enabled", launchCta.enabled);
    return model;
}

QString launchIntentBoundaryKindLabel(nova::deck::DeckLaunchIntentBoundaryKind kind) {
    switch (kind) {
    case nova::deck::DeckLaunchIntentBoundaryKind::PreviewOnly:
        return QStringLiteral("preview_only");
    }
    return QStringLiteral("unknown");
}

QVariantMap toLaunchIntentBoundaryModel(const nova::deck::DeckLaunchIntentBoundary& boundary) {
    QVariantMap model;
    model.insert("id", toQString(boundary.id));
    model.insert("kind", launchIntentBoundaryKindLabel(boundary.kind));
    model.insert("label", toQString(boundary.label));
    model.insert("reason", toQString(boundary.reason));
    model.insert("previewOnly", boundary.previewOnly);
    model.insert("allowsNetwork", boundary.allowsNetwork);
    model.insert("allowsProcessExecution", boundary.allowsProcessExecution);
    model.insert("allowsMoonlight", boundary.allowsMoonlight);
    model.insert("allowsHostMutation", boundary.allowsHostMutation);
    return model;
}

QVariantMap toLaunchIntentPreviewModel(
    const nova::deck::DeckLaunchIntent& intent,
    const nova::deck::DeckStreamIntent& streamIntent) {
    QVariantMap model;
    model.insert("hostId", toQString(intent.host.id));
    model.insert("hostDisplayName", toQString(intent.host.displayName));
    model.insert("gameId", toQString(intent.game.libraryId));
    model.insert("gameTitle", toQString(intent.game.title));
    model.insert("streamProfileId", toQString(intent.streamProfile.id));
    model.insert("streamProfileLabel", toQString(intent.streamProfile.displayName));
    model.insert("preflightReason", toQString(intent.preflight.reason));
    model.insert("publicCopy", toQString(intent.publicPreviewCopy));
    model.insert("inertPreviewUri", toQString(intent.inertPreviewUri));
    model.insert("streamLifecycleCopy", toQString(streamIntent.publicCopy));
    model.insert("noopPreview", true);
    model.insert("notStarted", true);
    return model;
}

QVariantMap toPreviewCopyActionModel(const nova::deck::DeckLaunchPreviewCopyAction& copyAction) {
    QVariantMap model;
    model.insert("id", toQString(copyAction.id));
    model.insert("label", toQString(copyAction.label));
    model.insert("previewText", toQString(copyAction.previewText));
    model.insert("idleStatusLabel", toQString(copyAction.idleStatusLabel));
    model.insert("successToast", toQString(copyAction.successToast));
    model.insert("inertToast", toQString(copyAction.inertToast));
    model.insert("enabled", copyAction.enabled);
    model.insert("copyOnly", copyAction.copyOnly);
    model.insert("uiLocalClipboardOnly", copyAction.uiLocalClipboardOnly);
    model.insert("executable", copyAction.executable);
    return model;
}

QVariantMap toPresenterReadinessModel(const nova::deck::stream::DeckVaapiPresenterReadinessReport& report) {
    QVariantMap model;
    model.insert("statusCode", toQString(report.statusCode));
    model.insert("label", toQString(report.label));
    model.insert("detail", toQString(report.detail));
    model.insert("ready", report.ready);
    model.insert("hardwarePresenterPlanned", report.hardwarePresenterPlanned);
    model.insert("drmPrimeObjectCount", report.importPlan.drmPrimeObjectCount);
    model.insert("drmPrimeLayerCount", report.importPlan.drmPrimeLayerCount);
    return model;
}

int intArgumentAfter(const QStringList& arguments, const QString& flag, const int fallback) {
    const int index = arguments.indexOf(flag);
    if (index < 0 || index + 1 >= arguments.size()) {
        return fallback;
    }
    bool ok = false;
    const int value = arguments.at(index + 1).toInt(&ok);
    return ok ? value : fallback;
}

QString stringArgumentAfter(const QStringList& arguments, const QString& flag) {
    const int index = arguments.indexOf(flag);
    if (index < 0 || index + 1 >= arguments.size()) {
        return QString{};
    }
    return arguments.at(index + 1);
}

void captureFrontendSmokeFrame(QQuickWindow* window, const QString& frontendSmokeCapturePath) {
    if (window == nullptr || frontendSmokeCapturePath.isEmpty()) {
        return;
    }
    QFileInfo captureInfo(frontendSmokeCapturePath);
    if (!captureInfo.absoluteDir().exists()) {
        QDir().mkpath(captureInfo.absolutePath());
    }
    const QImage frame = window->grabWindow();
    if (!frame.isNull() && frame.save(frontendSmokeCapturePath)) {
        qInfo().noquote() << "Nova Linux frontend smoke capture"
                          << frontendSmokeCapturePath
                          << QStringLiteral("size=%1x%2").arg(frame.width()).arg(frame.height());
        return;
    }
    qWarning().noquote() << "Nova Linux frontend smoke capture failed" << frontendSmokeCapturePath;
}

QString boolLabel(const QVariant& value) {
    return value.toBool() ? QStringLiteral("true") : QStringLiteral("false");
}

void writeBackendDtoInteractionSmokeArtifact(QObject* rootObject, const QString& artifactPath) {
    if (rootObject == nullptr || artifactPath.isEmpty()) {
        return;
    }

    QVariant returned;
    const bool invoked = QMetaObject::invokeMethod(
        rootObject,
        "runBackendDtoPreviewInteractionSmoke",
        Q_RETURN_ARG(QVariant, returned));

    QFileInfo artifactInfo(artifactPath);
    if (!artifactInfo.absoluteDir().exists()) {
        QDir().mkpath(artifactInfo.absolutePath());
    }

    QFile artifact(artifactPath);
    if (!artifact.open(QIODevice::WriteOnly | QIODevice::Truncate | QIODevice::Text)) {
        qWarning().noquote() << "Nova Linux backend-dto-interaction-smoke artifact failed" << artifactPath;
        return;
    }

    const QVariantMap report = returned.toMap();
    QTextStream stream(&artifact);
    stream << "Nova Linux backend DTO interaction smoke\n";
    stream << "invoked=" << (invoked ? "true" : "false") << "\n";
    stream << "preflight_button=" << report.value(QStringLiteral("preflightButton")).toString() << "\n";
    stream << "diagnostics_button=" << report.value(QStringLiteral("diagnosticsButton")).toString() << "\n";
    stream << "preflight_status=" << report.value(QStringLiteral("preflightStatus")).toString() << "\n";
    stream << "preflight_blockers=" << report.value(QStringLiteral("preflightBlockerCodes")).toString() << "\n";
    stream << "preflight_launch_dry_run_allowed=" << boolLabel(report.value(QStringLiteral("preflightLaunchDryRunAllowed"))) << "\n";
    stream << "preflight_stream_allowed=" << boolLabel(report.value(QStringLiteral("preflightStreamAllowed"))) << "\n";
    stream << "preflight_backend_power_started=" << boolLabel(report.value(QStringLiteral("preflightBackendPowerStarted"))) << "\n";
    stream << "preflight_public_copy=" << report.value(QStringLiteral("preflightPublicCopy")).toString() << "\n";
    stream << "dto_contract=" << report.value(QStringLiteral("dtoContractId")).toString() << "\n";
    stream << "dto_owner=" << report.value(QStringLiteral("dtoOwnerCode")).toString() << "\n";
    stream << "dto_privacy=" << report.value(QStringLiteral("dtoPrivacyCode")).toString() << "\n";
    stream << "dto_readiness=" << report.value(QStringLiteral("dtoReadinessCode")).toString() << "\n";
    stream << "dto_collapsed_summary=" << report.value(QStringLiteral("dtoCollapsedSummary")).toString() << "\n";
    stream << "dto_player_state_provenance=" << report.value(QStringLiteral("playerStateProvenance")).toString() << "\n";
    stream << "dto_player_state_focus_order=" << report.value(QStringLiteral("playerStateFocusOrder")).toString() << "\n";
    stream << "dto_player_state_focus_order_copy=" << report.value(QStringLiteral("playerStateFocusOrderCopy")).toString() << "\n";
    stream << "diagnostics_status=" << report.value(QStringLiteral("diagnosticsStatus")).toString() << "\n";
    stream << "diagnostics_privacy=" << report.value(QStringLiteral("diagnosticsPrivacyCode")).toString() << "\n";
    stream << "diagnostics_copy=" << report.value(QStringLiteral("diagnosticsCopyText")).toString() << "\n";
    artifact.close();

    qInfo().noquote() << "Nova Linux backend-dto-interaction-smoke artifact" << artifactPath;
}

void writeBackendReadOnlyStateMatrixSmokeArtifact(QObject* rootObject, const QString& artifactPath) {
    if (rootObject == nullptr || artifactPath.isEmpty()) {
        return;
    }

    QVariant returned;
    const bool invoked = QMetaObject::invokeMethod(
        rootObject,
        "runBackendReadOnlyStateMatrixSmoke",
        Q_RETURN_ARG(QVariant, returned));

    QFileInfo artifactInfo(artifactPath);
    if (!artifactInfo.absoluteDir().exists()) {
        QDir().mkpath(artifactInfo.absolutePath());
    }

    QFile artifact(artifactPath);
    if (!artifact.open(QIODevice::WriteOnly | QIODevice::Truncate | QIODevice::Text)) {
        qWarning().noquote() << "Nova Linux backend-readonly-state-matrix-smoke artifact failed" << artifactPath;
        return;
    }

    QTextStream stream(&artifact);
    stream << "Nova Linux backend read-only state matrix smoke\n";
    stream << "invoked=" << (invoked ? "true" : "false") << "\n";
    const QVariantList states = returned.toList();
    for (const auto& row : states) {
        const QVariantMap state = row.toMap();
        stream << "matrix_scenario=" << state.value(QStringLiteral("scenarioId")).toString()
               << " label=" << state.value(QStringLiteral("scenarioLabel")).toString()
               << " hosts=" << state.value(QStringLiteral("hostCount")).toInt()
               << " games=" << state.value(QStringLiteral("gameCount")).toInt()
               << " status=" << state.value(QStringLiteral("preflightStatus")).toString()
               << " blockers=" << state.value(QStringLiteral("blockerCodes")).toString()
               << " backendPowerStarted=" << boolLabel(state.value(QStringLiteral("backendPowerStarted")))
               << " dtoContract=" << state.value(QStringLiteral("dtoContractId")).toString()
               << " dtoPrivacy=" << state.value(QStringLiteral("dtoPrivacyCode")).toString()
               << " dtoReadiness=" << state.value(QStringLiteral("dtoReadinessCode")).toString()
               << " primary=" << state.value(QStringLiteral("primaryBlockerCopy")).toString()
               << " stateHeadline=" << state.value(QStringLiteral("productStateHeadline")).toString()
               << " stateAction=" << state.value(QStringLiteral("productStateAction")).toString()
               << " stateSafety=" << state.value(QStringLiteral("productStateSafety")).toString()
               << " stateProvenance=" << state.value(QStringLiteral("productStateProvenance")).toString()
               << " stateFocusOrder=" << state.value(QStringLiteral("productStateFocusOrder")).toString()
               << " diagnostics=" << state.value(QStringLiteral("secondaryDiagnosticsCopy")).toString()
               << " dtoParity=" << state.value(QStringLiteral("dtoParityDiagnostics")).toString()
               << " collapsedFirstPaint=" << boolLabel(state.value(QStringLiteral("collapsedFirstPaint")))
               << " expansionToggle=" << state.value(QStringLiteral("expansionToggleObject")).toString()
               << " controllerReachable=" << boolLabel(state.value(QStringLiteral("expansionToggleControllerReachable")))
               << " expandedVisible=" << boolLabel(state.value(QStringLiteral("expandedDiagnosticsVisible")))
               << " expandedDiagnosticsCopy=" << state.value(QStringLiteral("expandedDiagnosticsCopy")).toString()
               << " expandedDtoParityCopy=" << state.value(QStringLiteral("expandedDtoParityCopy")).toString()
               << "\n";
    }
    artifact.close();

    qInfo().noquote() << "Nova Linux backend-readonly-state-matrix-smoke artifact" << artifactPath;
}

void writeExpandedDiagnosticsFrameSmokeArtifact(QObject* rootObject, const QString& artifactPath) {
    if (rootObject == nullptr || artifactPath.isEmpty()) {
        return;
    }

    QVariant returned;
    const bool invoked = QMetaObject::invokeMethod(
        rootObject,
        "runExpandedDiagnosticsFrameSmoke",
        Q_RETURN_ARG(QVariant, returned));

    QFileInfo artifactInfo(artifactPath);
    if (!artifactInfo.absoluteDir().exists()) {
        QDir().mkpath(artifactInfo.absolutePath());
    }

    QFile artifact(artifactPath);
    if (!artifact.open(QIODevice::WriteOnly | QIODevice::Truncate | QIODevice::Text)) {
        qWarning().noquote() << "Nova Linux expanded-diagnostics-frame-smoke artifact failed" << artifactPath;
        return;
    }

    const QVariantMap report = returned.toMap();
    QTextStream stream(&artifact);
    stream << "Nova Linux expanded diagnostics frame smoke\n";
    stream << "invoked=" << (invoked ? "true" : "false") << "\n";
    stream << "liveExpandedBy=" << report.value(QStringLiteral("liveExpandedBy")).toString() << "\n";
    stream << "expandedFrameFocusTarget=" << report.value(QStringLiteral("expandedFrameFocusTarget")).toString() << "\n";
    stream << "expandedDiagnosticsLaneFocusTarget=" << report.value(QStringLiteral("expandedDiagnosticsLaneFocusTarget")).toString() << "\n";
    stream << "expandedDiagnosticsLaneReadable=" << boolLabel(report.value(QStringLiteral("expandedDiagnosticsLaneReadable"))) << "\n";
    stream << "expandedDensityRowsPaged=" << boolLabel(report.value(QStringLiteral("expandedDensityRowsPaged"))) << "\n";
    stream << "expandedDiagnosticsPageAffordanceVisible=" << boolLabel(report.value(QStringLiteral("expandedDiagnosticsPageAffordanceVisible"))) << "\n";
    stream << "expandedDiagnosticsPageAffordancePosition=" << report.value(QStringLiteral("expandedDiagnosticsPageAffordancePosition")).toString() << "\n";
    stream << "expandedDiagnosticsPageAffordanceText=" << report.value(QStringLiteral("expandedDiagnosticsPageAffordanceText")).toString() << "\n";
    stream << "expandedDiagnosticsScrollNavigationMoved=" << boolLabel(report.value(QStringLiteral("expandedDiagnosticsScrollNavigationMoved"))) << "\n";
    stream << "expandedDiagnosticsPostScrollCue=" << report.value(QStringLiteral("expandedDiagnosticsPostScrollCue")).toString() << "\n";
    stream << "expandedDiagnosticsPostScrollCueContrast=" << report.value(QStringLiteral("expandedDiagnosticsPostScrollCueContrast")).toString() << "\n";
    stream << "expandedDiagnosticsPostScrollCueSpacing=" << report.value(QStringLiteral("expandedDiagnosticsPostScrollCueSpacing")).toString() << "\n";
    stream << "expandedDiagnosticsPostScrollCueOverlapsBlocker=" << boolLabel(report.value(QStringLiteral("expandedDiagnosticsPostScrollCueOverlapsBlocker"))) << "\n";
    stream << "expandedDiagnosticsPostScrollTarget=" << report.value(QStringLiteral("expandedDiagnosticsPostScrollTarget")).toString() << "\n";
    stream << "expandedDiagnosticsFocusAffordance=" << report.value(QStringLiteral("expandedDiagnosticsFocusAffordance")).toString() << "\n";
    stream << "expandedDiagnosticsPage2Readable=" << boolLabel(report.value(QStringLiteral("expandedDiagnosticsPage2Readable"))) << "\n";
    stream << "expandedDiagnosticsLaneHeight=" << report.value(QStringLiteral("expandedDiagnosticsLaneHeight")).toInt() << "\n";
    stream << "expandedFrameReadable=" << boolLabel(report.value(QStringLiteral("expandedFrameReadable"))) << "\n";
    stream << "expandedFrameSanitized=" << boolLabel(report.value(QStringLiteral("expandedFrameSanitized"))) << "\n";
    stream << "expandedFrameFirstPaintCrowding=" << boolLabel(report.value(QStringLiteral("expandedFrameFirstPaintCrowding"))) << "\n";
    stream << "expandedDiagnosticsCopy=" << report.value(QStringLiteral("expandedDiagnosticsCopy")).toString() << "\n";
    stream << "expandedDtoParityCopy=" << report.value(QStringLiteral("expandedDtoParityCopy")).toString() << "\n";
    stream << "expandedPublicCopy=" << report.value(QStringLiteral("expandedPublicCopy")).toString() << "\n";
    stream << "expandedBlockersCopy=" << report.value(QStringLiteral("expandedBlockersCopy")).toString() << "\n";
    artifact.close();

    qInfo().noquote() << "Nova Linux expanded-diagnostics-frame-smoke artifact" << artifactPath;
}

struct NativeLaunchOptions {
    QString title;
    int appIdOverride = 0;
    int waitMs = 15000;
    int bitrateKbps = 20000;
    int width = 1280;
    int height = 800;
    int fps = 60;
    int videoFormat = VIDEO_FORMAT_H264;
    bool modeValid = true;
};

NativeLaunchOptions parseNativeLaunchOptions(const QStringList& arguments) {
    NativeLaunchOptions options;
    options.title = stringArgumentAfter(arguments, QStringLiteral("--native-launch"));
    options.appIdOverride = intArgumentAfter(arguments, QStringLiteral("--native-app-id"), 0);
    options.waitMs = intArgumentAfter(arguments, QStringLiteral("--native-wait-ms"), 15000);
    options.bitrateKbps = intArgumentAfter(arguments, QStringLiteral("--native-bitrate-kbps"), 20000);
    const auto codec = stringArgumentAfter(arguments, QStringLiteral("--native-codec"));
    if (codec == "hevc") options.videoFormat = VIDEO_FORMAT_H265;
#ifdef NOVA_DECK_BUILD_PYROWAVE
    else if (codec == "pyrowave") options.videoFormat = VIDEO_FORMAT_PYROWAVE;
#endif
    else if (!codec.isEmpty() && codec != "h264") options.modeValid = false;
    const QString mode = stringArgumentAfter(arguments, QStringLiteral("--native-mode"));
    if (!mode.isEmpty()) {
        const QStringList parts = mode.split(QLatin1Char('x'));
        bool wOk = false;
        bool hOk = false;
        bool fOk = false;
        if (parts.size() == 3) {
            options.width = parts[0].toInt(&wOk);
            options.height = parts[1].toInt(&hOk);
            options.fps = parts[2].toInt(&fOk);
        }
        options.modeValid = options.modeValid && wOk && hOk && fOk && options.width > 0 && options.height > 0 && options.fps > 0;
    }
    return options;
}

std::string nativeStateLabel(const nova::deck::stream::DeckStreamSessionState state) {
    return QtPreviewLifecycleBridge::lifecycleStateLabel(state).toStdString();
}

void printNativeReportLine(const char* phase, const nova::deck::stream::DeckGuardedPreviewLifecycleReport& report) {
    std::cout << "nova-deck native: " << phase
              << " statusCode=" << report.statusCode
              << " state=" << nativeStateLabel(report.state)
              << " networkStarted=" << (report.networkStarted ? "true" : "false")
              << " reason=\"" << report.reason << "\"" << std::endl;
}

/**
 * --native-launch "<title>" is the headless proof of the Deck's own stream
 * path: ask the selected live host to start the title, open the
 * moonlight-common-c session through the guarded gate with an operator start
 * authorization, count decoded hardware frames for a while, then stop the
 * stream and ask the host to end the app. One line per phase, then a summary.
 * Nothing here names the host address or the session material; the
 * transition reasons and counters are the whole story.
 * Exit codes: 0 streamed and decoded at least one hardware frame; 2 could not
 * ask (no identity, no selected host, unknown title, host unreachable);
 * 3 the host refused the launch; 4 the connection failed or ended early;
 * 5 the stream ran but no hardware frame was decoded.
 */
int nativeLaunchCommand(
    const QStringList& arguments,
    const std::optional<nova::deck::identity::DeckMoonlightIdentity>& identity,
    const std::optional<nova::deck::backend::DeckLiveHostLibrarySnapshot>& snapshot,
    nova::deck::stream::DeckGuardedPreviewLifecycleGate& gate) {
    using nova::deck::stream::DeckStreamSessionState;
    const NativeLaunchOptions options = parseNativeLaunchOptions(arguments);
    if (!options.modeValid) {
        std::cout << "nova-deck native: invalid --native-mode or unavailable --native-codec" << std::endl;
        return 2;
    }
#ifdef NOVA_DECK_BUILD_PYROWAVE
    if (options.videoFormat == VIDEO_FORMAT_PYROWAVE) {
        const auto support = nova::deck::stream::cachedPyrowaveDecodeSupport();
        if (!support.limits.supports(options.width, options.height)) {
            std::cout << "nova-deck native: " << (support.reason.isEmpty()
                ? "The stream size exceeds this device's PyroWave limits." : support.reason.toStdString()) << std::endl;
            return 2;
        }
    }
#endif
    if (!identity || !snapshot || snapshot->selectedHostId.empty()) {
        std::cout << "nova-deck native: no live host selected; Moonlight identity or a reachable Polaris host is missing" << std::endl;
        return 2;
    }
    const auto* host = identity->hostById(snapshot->selectedHostId);
    if (host == nullptr || !host->hasServerCertificate()) {
        std::cout << "nova-deck native: the selected host has no pinned server certificate in Moonlight's identity" << std::endl;
        return 2;
    }
    int httpsPort = 0;
    for (const auto& probe : snapshot->probes) {
        if (probe.hostId == host->stableId()) {
            httpsPort = probe.resolvedHttpsPort;
        }
    }
    if (httpsPort <= 0) {
        httpsPort = nova::deck::identity::polarisHttpsPortForMoonlightHttpPort(host->preferredHttpPort());
    }
    const auto client = nova::deck::backend::polarisClientForHost(*identity, *host, httpsPort, std::chrono::milliseconds(4000));

    // Resolve the title against the live library first, then Moonlight's cached
    // app list, unless an app id was given outright.
    int appId = options.appIdOverride;
    std::string resolvedTitle = options.title.toStdString();
    std::string gameId;
    if (appId == 0) {
        const auto games = client.fetchAllGames();
        if (games.ok()) {
            for (const auto& game : *games.value) {
                if (QString::fromStdString(game.name).compare(options.title, Qt::CaseInsensitive) == 0) {
                    appId = game.appId;
                    resolvedTitle = game.name;
                    gameId = game.id;
                    break;
                }
            }
        }
        if (appId == 0) {
            for (const auto& app : host->apps) {
                if (QString::fromStdString(app.name).compare(options.title, Qt::CaseInsensitive) == 0) {
                    appId = app.id;
                    resolvedTitle = app.name;
                    break;
                }
            }
        }
        if (appId == 0) {
            std::cout << "nova-deck native: title \"" << options.title.toStdString() << "\" was not found in the live library"
                      << " (polaris " << (games.ok() ? std::to_string(games.value->size()) : std::string("unavailable"))
                      << ", cached " << host->apps.size() << ")" << std::endl;
            return 2;
        }
    }
    if (gameId.empty()) {
        gameId = "app-" + std::to_string(appId);
    }
    std::cout << "nova-deck native: host=\"" << host->displayName() << "\" [" << host->stableId() << "]"
              << " title=\"" << resolvedTitle << "\" appId=" << appId
              << " mode=" << options.width << "x" << options.height << "x" << options.fps
              << " bitrateKbps=" << options.bitrateKbps << " waitMs=" << options.waitMs << std::endl;

    // One request feeds both the launch and the session, so the host encodes
    // exactly what the client prepared to decode.
    const nova::deck::stream::DeckStreamRequest request{
        .hostId = host->stableId(),
        .gameId = gameId,
        .width = options.width,
        .height = options.height,
        .fps = options.fps,
        .bitrateKbps = options.bitrateKbps,
        .videoFormat = options.videoFormat,
    };
    const auto launch = nova::deck::stream::launchRequestForStream(request, appId);
    const auto keys = nova::deck::stream::generateStreamKeys();
    const auto fetcher = nova::deck::stream::fetcherOverPolarisClient(client);
    std::cout << "nova-deck native: session keys generated; asking the host to start the title" << std::endl;
    const auto build = nova::deck::stream::buildStreamConnection(fetcher, host->preferredAddress(), launch, keys);
    if (!build.ok) {
        std::cout << "nova-deck native: host session not assembled: " << build.error
                  << " (launchRefused=" << (build.launchRefused ? "true" : "false")
                  << " hostStatus=" << build.launchStatusCode
                  << (build.launchStatusMessage.empty() ? std::string{} : " \"" + build.launchStatusMessage + "\"") << ")" << std::endl;
        return build.launchRefused ? 3 : 2;
    }
    std::cout << "nova-deck native: host session assembled: rtsp url received, hostToken="
              << (build.connectionInfo.hostSessionToken.empty() ? "none" : "received")
              << " codecModeSupport=" << build.connectionInfo.serverCodecModeSupport << std::endl;

    nova::deck::stream::DeckOperatorStartAuthorizationPolicy operatorPolicy;
    operatorPolicy.authorizeStart("deck-cli-native-launch-operator-approved");
    const auto started = gate.startAuthorizedHostSession(operatorPolicy.snapshot(), request, build.connectionInfo, fetcher);
    printNativeReportLine("start", started);

    bool connectionEndedEarly = false;
    if (started.statusCode == "host-network-started") {
        QElapsedTimer deadline;
        deadline.start();
        qint64 nextProgressMs = 2000;
        // The connection's own threads deliver frames; this loop only watches.
        // The timed processEvents overload never waits, so sleep between passes.
        while (deadline.elapsed() < options.waitMs) {
            QCoreApplication::processEvents();
            QThread::msleep(100);
            if (gate.sessionState() != DeckStreamSessionState::Active) {
                connectionEndedEarly = true;
                std::cout << "nova-deck native: the session left the active state after " << deadline.elapsed() << " ms" << std::endl;
                break;
            }
            if (deadline.elapsed() >= nextProgressMs) {
                const auto renderer = gate.rendererLifecycle();
                const auto audio = gate.audioLifecycle();
                std::cout << "nova-deck native: t=" << deadline.elapsed() << "ms"
                          << " decodedHardwareFrames=" << renderer.decodedHardwareFrames
                          << " submitCalls=" << renderer.submitCalls
                          << " videoBytes=" << renderer.videoBytes
                          << " refusedFrames=" << renderer.refusedFrames
                          << " audioSampleCalls=" << audio.sampleCalls
                          << " audioDecodedFrames=" << audio.decodedFrames
                          << " audioSubmittedFrames=" << audio.submittedFrames
                          << " audioDiscardedFrames=" << audio.discardedFrames
                          << " audioRecoveries=" << audio.audioRecoveries
                          << " audioRecoveryAttempts=" << audio.audioRecoveryAttempts
                          << " audioOutputRecovering=" << (audio.outputRecovering ? "true" : "false")
                          << " audioOutputStreaming=" << (audio.outputStreaming ? "true" : "false")
                          << " audioOutputReady=" << (audio.outputReady ? "true" : "false") << std::endl;
                nextProgressMs += 2000;
            }
        }
    }

    const auto stopped = gate.stop();
    printNativeReportLine("stop", stopped);

    const auto renderer = gate.rendererLifecycle();
    const auto audio = gate.audioLifecycle();
    const auto moonlight = gate.connectionStatus();
    const auto transitions = gate.transitions();
    std::cout << "nova-deck native summary: statusCode=" << stopped.statusCode
              << " state=" << nativeStateLabel(stopped.state)
              << " startStatusCode=" << started.statusCode
              << " hostConnectionTornDown=" << (stopped.hostConnectionTornDown ? "true" : "false")
              << " transitions=" << transitions.size() << std::endl;
    for (const auto& transition : transitions) {
        std::cout << "  - " << nativeStateLabel(transition.state) << ": " << transition.reason << std::endl;
    }
    std::cout << "nova-deck native renderer: setupCalls=" << renderer.setupCalls
              << " startCalls=" << renderer.startCalls
              << " submitCalls=" << renderer.submitCalls
              << " decodedHardwareFrames=" << renderer.decodedHardwareFrames
              << " presentedHardwareFrames=" << renderer.presentedHardwareFrames
              << " videoBytes=" << renderer.videoBytes
              << " refusedFrames=" << renderer.refusedFrames
              << " videoWorkSamples=" << renderer.videoWorkSamples
              << " videoWorkMicros=" << renderer.videoWorkMicros
              << " stopCalls=" << renderer.stopCalls
              << " cleanupCalls=" << renderer.cleanupCalls
              << " videoFormat=" << renderer.videoFormat
              << " size=" << renderer.width << "x" << renderer.height << "@" << renderer.redrawRate
              << " runtimeStatus=\"" << renderer.runtimeStatus << "\""
              << " lastRuntimeError=\"" << renderer.lastRuntimeError << "\"" << std::endl;
    std::cout << "nova-deck native audio: initCalls=" << audio.initCalls
              << " sampleCalls=" << audio.sampleCalls
              << " lastSampleLength=" << audio.lastSampleLength
              << " audioConfiguration=" << audio.audioConfiguration
              << " decodedFrames=" << audio.decodedFrames
              << " concealedFrames=" << audio.concealedFrames
              << " queuedFrames=" << audio.queuedFrames
              << " submittedFrames=" << audio.submittedFrames
              << " silenceFrames=" << audio.silenceFrames
              << " droppedFrames=" << audio.droppedFrames
              << " discardedFrames=" << audio.discardedFrames
              << " audioRecoveries=" << audio.audioRecoveries
              << " audioRecoveryAttempts=" << audio.audioRecoveryAttempts
              << " decodeErrors=" << audio.decodeErrors
              << " lastError=\"" << audio.lastError << "\"" << std::endl;
    std::cout << "nova-deck native moonlight: connectionStarted=" << (moonlight.connectionStarted ? "true" : "false")
              << " terminated=" << (moonlight.terminated ? "true" : "false")
              << " terminationErrorCode=" << moonlight.terminationErrorCode
              << " lastStage=" << moonlight.lastStage
              << " failedStage=" << moonlight.failedStage
              << " failedStageErrorCode=" << moonlight.failedStageErrorCode << std::endl;
    std::cout << "nova-deck native host cancel: requested=" << (stopped.hostCancelRequested ? "true" : "false")
              << " cancelled=" << (stopped.hostCancelled ? "true" : "false")
              << " summary=\"" << stopped.hostCancelSummary << "\"" << std::endl;

    int exitCode = 0;
    if (started.statusCode != "host-network-started" || connectionEndedEarly) {
        exitCode = 4;
    } else if (renderer.decodedHardwareFrames == 0) {
        exitCode = 5;
    }
    std::cout << "nova-deck native: exit=" << exitCode << std::endl;
    return exitCode;
}
} // namespace

/**
 * --register-steam-shortcut adds Nova to Steam as a non-Steam game so Game
 * Mode can launch it. It runs before any window exists so it works from a
 * terminal or over SSH, and refuses while Steam is open, because Steam
 * rewrites shortcuts.vdf on exit. Exit codes: 0 registered, 5 refused.
 */
int registerSteamShortcutCommand(const QStringList& arguments) {
    std::error_code ec;
    const bool insideFlatpak = std::filesystem::exists("/.flatpak-info", ec);
    auto shortcut = nova::deck::runtime::novaSteamShortcut(insideFlatpak, QCoreApplication::applicationFilePath().toStdString());
    const QString exeOverride = stringArgumentAfter(arguments, QStringLiteral("--register-steam-exe"));
    if (!exeOverride.isEmpty()) {
        shortcut.exe = "\"" + exeOverride.toStdString() + "\"";
        shortcut.launchOptions = stringArgumentAfter(arguments, QStringLiteral("--register-steam-launch-options")).toStdString();
    }
    const auto result = nova::deck::runtime::registerNovaSteamShortcut(shortcut, insideFlatpak);
    std::cout << "nova-deck steam shortcut: " << (result.ok ? "ok" : "refused") << " · " << result.detail;
    if (result.appId != 0) {
        std::cout << " · appid=" << result.appId;
    }
    std::cout << " · files=" << result.written.size() << std::endl;
    return result.ok ? 0 : 5;
}

bool runPairingSetup(QGuiApplication& app, const QStringList& arguments, bool managePcs = false) {
    nova::deck::runtime::DeckPlaySettings pairingPreferences;
    nova::deck::runtime::DeckPairingController pairing;
    QObject::connect(&pairing, &nova::deck::runtime::DeckPairingController::hostPaired,
        &pairingPreferences, [&](const QString& hostId) { pairingPreferences.initializeKeepInStep(hostId); });
    nova::deck::runtime::DeckHostDiscovery discovery;
    QtDeckGamepadBridge gamepad;
    nova::deck::runtime::DeckWindowController windowController;
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("novaPairing", &pairing);
    engine.rootContext()->setContextProperty("novaDiscovery", &discovery);
    engine.rootContext()->setContextProperty("novaGamepad", &gamepad);
    const bool priorQuit = app.quitOnLastWindowClosed();
    app.setQuitOnLastWindowClosed(false);
    engine.loadFromModule("Nova.Deck", managePcs ? "SavedPcs" : "PairHost");
    if (engine.rootObjects().isEmpty()) { app.setQuitOnLastWindowClosed(priorQuit); return false; }
    auto* window = qobject_cast<QQuickWindow*>(engine.rootObjects().first());
    if (!window) { app.setQuitOnLastWindowClosed(priorQuit); return false; }
    windowController.watchWindow(window);
    QEventLoop pairingEventLoop;
    QObject::connect(window, &QWindow::visibleChanged, &pairingEventLoop, [&] { if (!window->isVisible()) pairingEventLoop.quit(); });
    QObject::connect(&app, &QCoreApplication::aboutToQuit, &pairingEventLoop, &QEventLoop::quit);
    const int smokeExit = arguments.contains("--smoke-exit") ? 100 :
        intArgumentAfter(arguments, QStringLiteral("--frontend-smoke-exit-after-ms"), 0);
    if (smokeExit > 0) QTimer::singleShot(smokeExit, window, [window] { window->close(); });
    const QString capture = stringArgumentAfter(arguments, QStringLiteral("--frontend-smoke-capture"));
    if (!capture.isEmpty()) QTimer::singleShot(400, window, [window, capture] { window->grabWindow().save(capture); });
    pairingEventLoop.exec();
    const bool openLibrary = window->property("openLibrary").toBool();
    app.setQuitOnLastWindowClosed(priorQuit);
    return openLibrary;
}

int runDeck(QGuiApplication& app, const QStringList& appArguments) {
    const auto encodedLink = stringArgumentAfter(appArguments, QStringLiteral("--game-link"));
    const auto gameLink = nova::deck::runtime::decodeGameLink(encodedLink);
    if (appArguments.contains("--game-link") && !gameLink) { std::cerr << "Nova game link is invalid.\n"; return 5; }
    bool fixtureRoute = false;
#ifdef NOVA_DECK_TESTING
    // Fixtures require an explicit testing route and are unavailable in Release.
    fixtureRoute = appArguments.contains("--fixture") || qEnvironmentVariableIntValue("NOVA_DECK_FRONTEND_SMOKE") == 1;
#endif
    const bool importedRoute = appArguments.contains("--live") || qEnvironmentVariableIntValue("NOVA_DECK_LIVE") == 1;
    bool standalone = gameLink.has_value() || appArguments.contains(QStringLiteral("--standalone")) || (!fixtureRoute && !importedRoute);
    const bool managePcs = appArguments.contains(QStringLiteral("--manage-pcs"));
    const bool pairRequested = managePcs || appArguments.contains(QStringLiteral("--pair"));
    if (pairRequested || (standalone && !appArguments.contains("--print-live-state") &&
                         !appArguments.contains("--native-launch") && [&] {
        const auto saved = nova::deck::identity::loadNativeIdentity();
        return !saved.ok() || saved.identity->hosts.empty();
    }())) {
        if (!runPairingSetup(app, appArguments, managePcs)) return 0;
        standalone = true;
    }

    const auto profile = nova::deck::defaultWindowProfile();
    const nova::deck::backend::DeckLaunchPreflightService readOnlyPreflightService;

    // --live reads the identity Moonlight-Qt already holds on this device and
    // asks Polaris for the library with it; nothing is launched and no session
    // is started. Ordinary launches use Nova-owned pairing; sample libraries
    // are restricted to explicit test routes.
    const bool liveRoute = standalone || appArguments.contains(QStringLiteral("--live")) || qEnvironmentVariableIntValue("NOVA_DECK_LIVE") == 1;
    const bool printLiveState = appArguments.contains(QStringLiteral("--print-live-state"));
    const bool nativeLaunch = appArguments.contains(QStringLiteral("--native-launch"));
    const bool nativeUi = standalone || appArguments.contains(QStringLiteral("--native-ui"));
    bool fixtureVideoSupport = false;
#ifdef NOVA_DECK_TESTING
    // UI fixtures run on machines without a VAAPI GPU. This explicit test-only
    // capability snapshot never authorizes a native stream and is absent from
    // the packaged Release build.
    fixtureVideoSupport = appArguments.contains("--frontend-smoke-codecs") &&
        appArguments.contains("--frontend-smoke-library-state") && !nativeLaunch;
#endif
    std::optional<nova::deck::backend::DeckLiveHostLibrarySnapshot> liveSnapshot;
    std::optional<nova::deck::identity::DeckMoonlightIdentity> liveIdentity;
    if (liveRoute || printLiveState || nativeLaunch) {
        liveIdentity = standalone ? nova::deck::identity::loadNativeIdentity().identity
                                  : nova::deck::identity::loadDefaultMoonlightIdentity();
        auto snapshotIdentity = liveIdentity.value_or(nova::deck::identity::DeckMoonlightIdentity{});
        if (standalone) snapshotIdentity.sourceLabel = "nova-native";
        liveSnapshot = nova::deck::backend::buildLiveSnapshot(snapshotIdentity,
            nova::deck::backend::polarisNetworkFetcher(snapshotIdentity, std::chrono::milliseconds(4000)));
        // Plain stdout on purpose: Qt routes qInfo to journald when stderr is
        // not a terminal, which hides a CLI summary from the person who asked.
        std::cout << nova::deck::backend::describeLiveSnapshotForTerminal(*liveSnapshot) << std::flush;
        if (printLiveState) {
            return liveSnapshot->identityLoaded ? 0 : 2;
        }
    }
    // The sample library only matters off the live route; an installed binary
    // without fixtures must still run --live.
    nova::deck::PolarisGameLibraryFixture sampleLibrary;
    if (!liveSnapshot) {
        sampleLibrary = nova::deck::loadSamplePolarisGameLibraryFixture();
    }
    std::unique_ptr<nova::deck::backend::DeckReadOnlyStateProvider> readOnlyStateProviderOwner;
    if (liveSnapshot) {
        readOnlyStateProviderOwner = std::make_unique<nova::deck::backend::DeckLiveReadOnlyStateProvider>(*liveSnapshot, readOnlyPreflightService);
    } else {
        readOnlyStateProviderOwner = std::make_unique<nova::deck::backend::DeckFixtureReadOnlyStateProvider>(sampleLibrary, readOnlyPreflightService);
    }
    const auto& readOnlyStateProvider = *readOnlyStateProviderOwner;
    const auto activeLibrary = liveSnapshot ? liveSnapshot->library : sampleLibrary;
    const auto backendReadOnlyStateMatrix = readOnlyStateProvider.stateMatrix();
    const QString selectedMatrixScenario = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-readonly-state"));
    const auto backendReadOnlyState = readOnlyStateProvider.stateForScenario(selectedMatrixScenario.toStdString());
    std::vector<nova::deck::DeckHostListItem> launchPreviewHosts;
    launchPreviewHosts.reserve(backendReadOnlyState.hosts.size());
    int launchPreviewHostRow = 0;
    for (const auto& host : backendReadOnlyState.hosts) {
        launchPreviewHosts.push_back(nova::deck::DeckHostListItem{
            .id = host.id,
            .displayName = host.displayName,
            .statusLabel = host.statusLabel,
            .row = launchPreviewHostRow,
            .initialFocus = host.initialFocus,
        });
        ++launchPreviewHostRow;
    }
    auto selectedLaunchLibrary = activeLibrary;
    if (backendReadOnlyState.games.empty()) {
        selectedLaunchLibrary.games.clear();
    }
    const std::string initialGameId = selectedLaunchLibrary.games.empty() ? std::string{} : selectedLaunchLibrary.games.front().id;
    const auto selectedBinding = nova::deck::resolveLaunchPreviewBinding(
        launchPreviewHosts,
        selectedLaunchLibrary,
        nova::deck::initialHostFocusTarget(launchPreviewHosts),
        initialGameId);
    const auto& selectedHostDetail = selectedBinding.hostDetail;
    const auto selectedHostDetailModel = backendReadOnlyState.hosts.empty()
        ? toHostDetailModel(selectedHostDetail)
        : toHostDetailModel(backendReadOnlyState.hosts.front());
    const auto& launchIntent = selectedBinding.intent;
    const auto streamIntent = nova::deck::resolveStreamIntent(launchIntent);
    const auto& launchCta = selectedBinding.launchCta;
    const auto& launchPreviewCopyAction = selectedBinding.copyAction;

    QtLocalClipboardBridge localClipboard;
    QtDeckGamepadBridge gamepadBridge;
    QtBackendPreviewBridge backendPreview;
    if (liveSnapshot) {
        for (const auto& host : liveSnapshot->hosts) {
            backendPreview.seedReadOnlyHostSummary(host);
        }
    }
    for (const auto& host : liveSnapshot ? std::vector<nova::deck::PolarisHostFixture>{} : sampleLibrary.hosts) {
        backendPreview.seedReadOnlyHostSummary(nova::deck::backend::DeckHostSummary{
            .id = host.id,
            .displayName = host.displayName,
            .state = nova::deck::backend::DeckHostState::Fixture,
            .endpointClass = nova::deck::backend::DeckEndpointClass::Unknown,
            .fixtureOnly = true,
            .hasEndpointCandidate = false,
            .polarisAvailable = true,
            .standardAppListAvailable = true,
            .publicStatusLabel = host.statusLabel.empty() ? "Backend-owned fixture summary · read-only" : host.statusLabel,
            .publicSubtitle = "Backend read-only host summary — no discovery, join-flow, endpoint, cert, or private material was read.",
            .publicProvenanceLabel = "fixture/read-only/backend-owned",
        });
    }
    using nova::deck::stream::DeckGuardedPreviewLifecycleGate;
    nova::deck::stream::DeckProductPreviewPipeline productPreviewPipeline;
    nova::deck::stream::DeckGuardedStreamSessionPreviewProducer productPreviewProducer;
    DeckGuardedPreviewLifecycleGate productPreviewLifecycleGate(productPreviewProducer);
    productPreviewLifecycleGate.attachProductPreviewPipeline(productPreviewPipeline);
    QtPreviewLifecycleBridge previewLifecycle(productPreviewLifecycleGate);
    // --native-launch runs the headless stream proof through the same gate the
    // shell uses and exits before any window exists.
    if (nativeLaunch) {
        return nativeLaunchCommand(appArguments, liveIdentity, liveSnapshot, productPreviewLifecycleGate);
    }
    const auto mediaProbe = nova::deck::stream::DeckLinuxMediaProbe::detect();
    const auto presenterReadiness = nova::deck::stream::DeckVaapiEglImagePresenter::readinessReportForPlan(
        nova::deck::stream::DeckQrhiVaapiImportPlan{
            .status = mediaProbe.runtimeVaapiDeviceAvailable
                ? nova::deck::stream::DeckQrhiVaapiImportStatus::DeckTargetUnavailable
                : nova::deck::stream::DeckQrhiVaapiImportStatus::NotAttempted,
            .detail = mediaProbe.runtimeVaapiDeviceAvailable
                ? std::string("Deck shell loaded; EGLImage presenter waits for a VAAPI frame and Qt Quick render target before host streaming starts")
                : mediaProbe.runtimeStatus,
        });
    qInfo().noquote() << "Nova Linux VAAPI/EGL presenter readiness"
                      << QString::fromStdString(presenterReadiness.statusCode)
                      << QString::fromStdString(presenterReadiness.detail);


    // Smoke-only shutdown checkpoints (Nova #434): fixed, flushed text with no
    // identifiers. Connected before every existing aboutToQuit slot of this run,
    // so it marks the boundary ahead of their synchronous shutdown work; the
    // scope object disconnects it when this run returns.
    const int frontendSmokeExitAfterMs = intArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-exit-after-ms"), 0);
    QObject smokeShutdownMarkerScope;
    if (frontendSmokeExitAfterMs > 0) {
        QObject::connect(&app, &QCoreApplication::aboutToQuit, &smokeShutdownMarkerScope, [] {
            std::cout << "NOVA_DECK_SMOKE_SHUTDOWN_V1 about-to-quit" << std::endl;
        });
    }

    // Constructed before the engine so it outlives every QML binding to it.
    // Native credentials are never passed to a Moonlight process that neither
    // owns that identity nor knows these saved hosts.
    QtMoonlightHandoffBridge handoffBridge(standalone ? std::nullopt : liveIdentity,
                                         standalone ? std::nullopt : liveSnapshot);
    const QString nativeDirectory = nova::deck::identity::nativeIdentityDirectory();
    nova::deck::runtime::DeckLibraryController libraryRefresh(liveIdentity,
        liveSnapshot.value_or(nova::deck::backend::DeckLiveHostLibrarySnapshot{}),
        [nativeDirectory] { return nova::deck::identity::loadNativeIdentity(nativeDirectory).identity; },
        [](const auto& identity) {
            // The controller's refresh probes only the selected PC, so only that PC also gives
            // its running game.
            return nova::deck::backend::polarisNetworkFetcher(identity, std::chrono::milliseconds(4000), true);
        });
    QtHostPresenceBridge hostPresenceBridge(libraryRefresh);
    if (standalone) {
        // Short intervals are only for explicit local UI smoke observations.
        const int interval = appArguments.contains("--frontend-smoke-library-state")
            ? std::clamp(intArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-library-refresh-ms"), 30000), 100, 30000)
            : 30000;
        libraryRefresh.configureAutomaticRefresh(interval, interval * 4);
        hostPresenceBridge.setMaxAge(std::chrono::milliseconds(interval));
    }
    nova::deck::runtime::DeckDisplayCapabilities displayCapabilities;
    nova::deck::runtime::DeckNativeSessionController nativeSession(nativeUi && !fixtureVideoSupport,
        standalone ? libraryRefresh.targetResolver()
                   : nova::deck::runtime::nativeTargetResolver(liveIdentity, liveSnapshot));
    nova::deck::runtime::DeckResumeState resumeState([&nativeSession](const auto& host, const auto& game, const auto& configuration, const auto& token) {
        return nativeSession.startObservedSession(host, game, configuration, token);
    });
    const auto updateResumeContext = [&] {
        const auto& snapshot = libraryRefresh.snapshot();
        resumeState.setContext(QString::fromStdString(snapshot.selectedHostId),
            libraryRefresh.steamIdentityKey() + ":" + libraryRefresh.state().value("destinationId").toString(),
            standalone ? libraryRefresh.resumeResolver() : nova::deck::runtime::DeckResumeResolver{});
    };
    QObject::connect(&libraryRefresh, &nova::deck::runtime::DeckLibraryController::snapshotChanged, &resumeState, updateResumeContext);
    QObject::connect(&libraryRefresh, &nova::deck::runtime::DeckLibraryController::stateChanged, &resumeState, [&] {
        if (libraryRefresh.busy()) resumeState.setContext({}, {}, {});
        else updateResumeContext();
    });
    updateResumeContext();
    nativeSession.setDisplayRateLimitReader(displayCapabilities.rateLimitReader());
    QObject::connect(&displayCapabilities, &nova::deck::runtime::DeckDisplayCapabilities::displayPreviewChanged,
        &nativeSession, [&] { nativeSession.setDisplayPreview(displayCapabilities.displayPreview()); });
    nova::deck::runtime::DeckSleepMonitor sleepMonitor(nativeUi);
    QObject::connect(&sleepMonitor, &nova::deck::runtime::DeckSleepMonitor::sleepingChanged,
        &nativeSession, &nova::deck::runtime::DeckNativeSessionController::setSystemSleeping);
    QObject::connect(&nativeSession, &nova::deck::runtime::DeckNativeSessionController::sleepPreparationFinished,
        &sleepMonitor, &nova::deck::runtime::DeckSleepMonitor::finishPreparation);
    nova::deck::runtime::DeckGameShortcuts gameShortcuts;
    nova::deck::runtime::DeckArtworkTints artworkTints;
    nova::deck::runtime::DeckAppShortcuts appShortcuts;
    QObject::connect(&app, &QCoreApplication::aboutToQuit, &appShortcuts, &nova::deck::runtime::DeckAppShortcuts::shutdown);
    nova::deck::runtime::DeckGameTools gameTools;
    nova::deck::runtime::DeckSteamControl steamControl;
    nova::deck::runtime::DeckHostPowerController hostPower;
    nova::deck::runtime::DeckHostWakeController hostWake;
    nova::deck::runtime::DeckHostSettingsController hostSettings;
    QObject::connect(&app, &QCoreApplication::aboutToQuit,
        &hostSettings, &nova::deck::runtime::DeckHostSettingsController::shutdown);
    nova::deck::runtime::DeckUpdates updates(nova::deck::runtime::DeckUpdates::installedOptions(standalone));
    QObject::connect(&updates, &nova::deck::runtime::DeckUpdates::quitRequested, &app, &QCoreApplication::quit);
    const auto updatePowerTarget = [&] {
        const auto& snapshot = libraryRefresh.snapshot();
        QString name;
        for (const auto& host : snapshot.hosts) if (host.id == snapshot.selectedHostId) name = toQString(host.displayName);
        hostWake.setTarget(standalone ? toQString(snapshot.selectedHostId) : QString{}, name);
        gameTools.setTarget(toQString(snapshot.selectedHostId), standalone ? libraryRefresh.gameToolsResolver() : nova::deck::runtime::DeckGameToolsResolver{});
        steamControl.setTarget(toQString(snapshot.selectedHostId), name, standalone ? libraryRefresh.steamResolver() : nova::deck::runtime::DeckSteamResolver{}, libraryRefresh.steamIdentityKey());
        hostPower.setTarget(toQString(snapshot.selectedHostId), name, standalone ? libraryRefresh.hostPowerResolver() : nova::deck::runtime::DeckHostPowerResolver{});
        hostSettings.setTarget(toQString(snapshot.selectedHostId), name, standalone ? libraryRefresh.hostSettingsResolver() : nova::deck::runtime::DeckHostSettingsResolver{});
    };
    updatePowerTarget();
    const auto coordinateHostActions = [&] {
        const bool streaming = nativeSession.busy() || nativeSession.systemSleeping();
        const bool maintenance = updates.busy() || steamControl.busy() || resumeState.busy();
        resumeState.setActionsBlocked(streaming || updates.busy() || steamControl.busy() || libraryRefresh.busy() || hostPower.busy() || hostSettings.busy() || gameTools.writing());
        steamControl.setBlocked(resumeState.busy() || updates.busy() || hostPower.busy() || hostSettings.busy() || gameTools.writing());
        hostWake.setBlocked(streaming || maintenance || hostPower.busy() || hostSettings.busy() || gameTools.busy() || libraryRefresh.busy());
        appShortcuts.setBlocked(streaming || maintenance);
        updates.setBlocked(resumeState.busy() || streaming || hostPower.busy() || hostSettings.busy() || gameTools.busy() || libraryRefresh.busy());
        hostPower.setSessionActive(streaming || maintenance || hostSettings.busy() || gameTools.busy());
        // Read-only game-plan checks must not revoke the open host-settings
        // review after a local default edit. Mutations retain mutual exclusion.
        hostSettings.setSessionActive(streaming || maintenance || hostPower.busy() || gameTools.writing());
        hostSettings.setBackgroundBlocked(libraryRefresh.busy());
        gameTools.setSessionActive(streaming || maintenance || hostPower.busy() || hostSettings.busy());
        libraryRefresh.setSessionBusy(streaming || maintenance || hostPower.busy() || hostSettings.busy() || gameTools.busy());
        if (standalone && !streaming) nativeSession.setTargetResolver(maintenance || libraryRefresh.busy() || hostPower.busy() || hostSettings.busy() || gameTools.writing() ? nova::deck::runtime::DeckNativeTargetResolver{} : libraryRefresh.targetResolver());
    };
    // The newest controller owns these connections so shutdown cannot invoke
    // the coordinator after its update/session guards have been destroyed.
    QObject::connect(&updates, &nova::deck::runtime::DeckUpdates::busyChanged, &updates, coordinateHostActions);
    QObject::connect(&libraryRefresh, &nova::deck::runtime::DeckLibraryController::stateChanged, &updates, coordinateHostActions);
    QObject::connect(&resumeState, &nova::deck::runtime::DeckResumeState::stateChanged, &updates, coordinateHostActions);
    coordinateHostActions();
    QObject::connect(&nativeSession, &nova::deck::runtime::DeckNativeSessionController::stateChanged,
        &updates, coordinateHostActions);
    QObject::connect(&steamControl, &nova::deck::runtime::DeckSteamControl::stateChanged, &updates, coordinateHostActions);
    QObject::connect(&hostPower, &nova::deck::runtime::DeckHostPowerController::stateChanged,
        &updates, coordinateHostActions);
    QObject::connect(&hostSettings, &nova::deck::runtime::DeckHostSettingsController::stateChanged,
        &updates, coordinateHostActions);
    QObject::connect(&sleepMonitor, &nova::deck::runtime::DeckSleepMonitor::sleepingChanged,
        &hostPower, [&](bool sleeping) { if (sleeping) hostPower.cancel(); });
    QObject::connect(&gameTools, &nova::deck::runtime::DeckGameTools::stateChanged, &updates, coordinateHostActions);
    gamepadBridge.setNativeSession(&nativeSession);
    nova::deck::runtime::DeckPlaySettings playSettings;
    nova::deck::runtime::DeckDesktopInputBridge desktopInput(nativeSession, playSettings);
    // Install the local window shortcut after desktop forwarding, so the chord
    // is consumed before host keyboard input on both presentation paths.
    nova::deck::runtime::DeckWindowController windowController;
    QObject::connect(&windowController, &nova::deck::runtime::DeckWindowController::modeAboutToChange,
        &nativeSession, &nova::deck::runtime::DeckNativeSessionController::showControls);
    playSettings.setVideoDecodeSupport(fixtureVideoSupport
        ? nova::deck::stream::DeckVideoDecodeSupport{.h264 = {4096, 4096}, .hevc = {1920, 1200}}
        : mediaProbe.videoDecodeSupport);
    if (!fixtureVideoSupport) playSettings.setPyrowaveProbe(nova::deck::stream::cachedPyrowaveDecodeSupport);
    QObject::connect(&nativeSession, &nova::deck::runtime::DeckNativeSessionController::pyrowaveSupportRefused,
        &playSettings, &nova::deck::runtime::DeckPlaySettings::invalidatePyrowaveSupport);
    hostSettings.setPlaySettings(&playSettings);
#ifdef NOVA_DECK_VULKAN_STREAM
    std::unique_ptr<nova::deck::runtime::DeckVulkanSessionView> vulkanSessionView;
    if (appArguments.contains(QStringLiteral("--experimental-vulkan-stream")))
        vulkanSessionView = std::make_unique<nova::deck::runtime::DeckVulkanSessionView>(nativeSession, displayCapabilities, playSettings, desktopInput, windowController);
#endif
    QQmlApplicationEngine engine;
    auto* libraryArtwork = new nova::deck::runtime::DeckLibraryArtwork;
    engine.addImageProvider(QStringLiteral("library-art"), libraryArtwork);
    QObject::connect(&gameTools, &nova::deck::runtime::DeckGameTools::libraryChanged, &libraryRefresh, [&] {
        const auto state = gameTools.state();
        libraryArtwork->invalidateGame(state.value("host").toString(), state.value("game").toString());
        libraryRefresh.refresh();
    });
    gameTools.setPreviewPublisher([libraryArtwork](const QString& host, const QString& game, QVariantList items) {
        return libraryArtwork->publishPreviews(host, game, std::move(items));
    }, [libraryArtwork] { libraryArtwork->clearPreviews(); });
    engine.rootContext()->setContextProperty("novaGameTools", &gameTools);
    gameShortcuts.setImageReader([libraryArtwork](const QString& key) { return libraryArtwork->requestImage(key, nullptr, {}); });
    engine.rootContext()->setContextProperty("novaGameShortcuts", &gameShortcuts);
    // Read-only lookups of tints the provider recorded while decoding; no request.
    artworkTints.setReader([libraryArtwork](const QString& source) { return libraryArtwork->tintFor(source); });
    engine.rootContext()->setContextProperty("novaArtworkTints", &artworkTints);
    engine.rootContext()->setContextProperty("novaAppShortcuts", &appShortcuts);
    engine.rootContext()->setContextProperty("novaGameLink", gameLink ? QVariantMap{{"host", gameLink->host}, {"game", gameLink->game}, {"destination", gameLink->destination}} : QVariantMap{});
    const auto libraryGames = standalone
        ? libraryArtwork->publish(libraryRefresh.snapshot(), libraryRefresh.targetResolver(), toLibraryGameModel(backendReadOnlyState.games))
        : toLibraryGameModel(backendReadOnlyState.games);
    gameShortcuts.setCatalog(toQString(libraryRefresh.snapshot().selectedHostId), libraryRefresh.state().value("destinationId", "desktop").toString(), libraryGames);
    engine.rootContext()->setContextProperty("novaStandalone", standalone);
    engine.rootContext()->setContextProperty("novaLibraryRefresh", &libraryRefresh);
    engine.rootContext()->setContextProperty("novaSteamControl", &steamControl);
    engine.rootContext()->setContextProperty("novaHostPower", &hostPower);
    engine.rootContext()->setContextProperty("novaHostWake", &hostWake);
    engine.rootContext()->setContextProperty("novaHostPresence", &hostPresenceBridge);
    engine.rootContext()->setContextProperty("novaHostSettings", &hostSettings);
    engine.rootContext()->setContextProperty("novaNativeSession", &nativeSession);
    engine.rootContext()->setContextProperty("novaResumeState", &resumeState);
    engine.rootContext()->setContextProperty("novaUpdates", &updates);
    engine.rootContext()->setContextProperty("novaPlaySettings", &playSettings);
    engine.rootContext()->setContextProperty("novaWindowController", &windowController);
    engine.rootContext()->setContextProperty("novaDesktopInput", &desktopInput);
#ifdef NOVA_DECK_VULKAN_STREAM
    engine.rootContext()->setContextProperty("novaVulkanPresentation", vulkanSessionView.get());
#else
    engine.rootContext()->setContextProperty("novaVulkanPresentation", QVariant::fromValue<QObject*>(nullptr));
#endif
    engine.rootContext()->setContextProperty("novaDisplayCapabilities", &displayCapabilities);
    engine.rootContext()->setContextProperty("novaDeckShellName", toQString(profile.shellName));
    engine.rootContext()->setContextProperty("novaDeckWidth", profile.width);
    engine.rootContext()->setContextProperty("novaDeckHeight", profile.height);
    engine.rootContext()->setContextProperty("novaDeckFullscreenPreferred", profile.fullscreenPreferred);
    engine.rootContext()->setContextProperty("novaBackendReadOnlyStateMatrix", toReadOnlyStateMatrixModel(backendReadOnlyStateMatrix));
    engine.rootContext()->setContextProperty("novaBackendReadOnlyState", toReadOnlyStateModel(backendReadOnlyState));
    engine.rootContext()->setContextProperty("novaLibraryFixtureSource", toQString(backendReadOnlyState.sourceLabel));
    engine.rootContext()->setContextProperty("novaLibraryReadOnly", backendReadOnlyState.readOnly);
    engine.rootContext()->setContextProperty(
        "novaBackendReadOnlyProvenance",
        standalone ? QStringLiteral("nova-pairing provenance")
        : liveSnapshot ? QString::fromUtf8(nova::deck::backend::kLiveProvenanceLabel.data(), static_cast<int>(nova::deck::backend::kLiveProvenanceLabel.size()))
                     : QStringLiteral("fixture provenance"));
    engine.rootContext()->setContextProperty("novaLibraryGames", libraryGames);
    engine.rootContext()->setContextProperty("novaLibraryHosts", toHostModel(backendReadOnlyState.hosts));
    engine.rootContext()->setContextProperty("novaSelectedHostDetail", selectedHostDetailModel);
    engine.rootContext()->setContextProperty("novaSelectedGameCard", toLibraryGameCardModel(selectedBinding.gameCard));
    engine.rootContext()->setContextProperty("novaSelectedLaunchPreviewText", toQString(selectedBinding.preview.text));
    engine.rootContext()->setContextProperty("novaHostLaunchCta", toLaunchCtaModel(launchCta));
    engine.rootContext()->setContextProperty("novaLaunchIntentBoundary", toLaunchIntentBoundaryModel(launchIntent.boundary));
    engine.rootContext()->setContextProperty("novaLaunchIntentPreview", toLaunchIntentPreviewModel(launchIntent, streamIntent));
    engine.rootContext()->setContextProperty("novaLaunchPreviewCopyAction", toPreviewCopyActionModel(launchPreviewCopyAction));
    engine.rootContext()->setContextProperty("novaPresenterReadiness", toPresenterReadinessModel(presenterReadiness));
    engine.rootContext()->setContextProperty("novaPreviewLifecycle", &previewLifecycle);
    engine.rootContext()->setContextProperty("novaHandoff", &handoffBridge);

    QObject::connect(&libraryRefresh, &nova::deck::runtime::DeckLibraryController::stateChanged,
        &engine, [&] {
            if (standalone && libraryRefresh.busy()) nativeSession.setTargetResolver({});
        });
    QObject::connect(&libraryRefresh, &nova::deck::runtime::DeckLibraryController::snapshotChanged,
        &updates, [&] {
            if (!standalone) return;
            updatePowerTarget();
            const auto& snapshot = libraryRefresh.snapshot();
            const nova::deck::backend::DeckLiveReadOnlyStateProvider provider(snapshot, readOnlyPreflightService);
            const auto state = provider.stateForScenario("live");
            coordinateHostActions();
            auto* context = engine.rootContext();
            auto publicState = toReadOnlyStateModel(state);
            publicState.insert("destinationId", libraryRefresh.state().value("destinationId"));
            const bool automatic = libraryRefresh.state().value("automatic").toBool();
            if (automatic && context->contextProperty("novaBackendReadOnlyState").toMap() == publicState) return;
            if (!engine.rootObjects().isEmpty())
                QMetaObject::invokeMethod(engine.rootObjects().first(), "prepareLibrarySnapshot", Q_ARG(QVariant, automatic));
            std::vector<nova::deck::DeckHostListItem> hosts;
            for (const auto& host : state.hosts) {
                hosts.push_back({.id = host.id, .displayName = host.displayName, .statusLabel = host.statusLabel,
                                 .row = static_cast<int>(hosts.size()), .initialFocus = host.initialFocus});
            }
            for (const auto& host : snapshot.hosts) backendPreview.seedReadOnlyHostSummary(host);
            const auto binding = nova::deck::resolveLaunchPreviewBinding(hosts, snapshot.library,
                snapshot.selectedHostId, snapshot.library.games.empty() ? std::string{} : snapshot.library.games.front().id);
            const auto refreshedGames = libraryArtwork->publish(snapshot, libraryRefresh.targetResolver(), toLibraryGameModel(state.games));
            gameShortcuts.setCatalog(toQString(snapshot.selectedHostId), libraryRefresh.state().value("destinationId", "desktop").toString(), refreshedGames);
            context->setContextProperties({
                {"novaBackendReadOnlyStateMatrix", toReadOnlyStateMatrixModel(provider.stateMatrix())},
                {"novaBackendReadOnlyState", publicState},
                {"novaLibraryFixtureSource", toQString(state.sourceLabel)},
                {"novaLibraryReadOnly", state.readOnly},
                {"novaLibraryGames", refreshedGames},
                {"novaLibraryHosts", toHostModel(state.hosts)},
                {"novaSelectedHostDetail", state.hosts.empty() ? toHostDetailModel(binding.hostDetail) : toHostDetailModel(state.hosts.front())},
                {"novaSelectedGameCard", toLibraryGameCardModel(binding.gameCard)},
                {"novaSelectedLaunchPreviewText", toQString(binding.preview.text)},
                {"novaHostLaunchCta", toLaunchCtaModel(binding.launchCta)},
                {"novaLaunchIntentBoundary", toLaunchIntentBoundaryModel(binding.intent.boundary)},
                {"novaLaunchIntentPreview", toLaunchIntentPreviewModel(binding.intent, nova::deck::resolveStreamIntent(binding.intent))},
                {"novaLaunchPreviewCopyAction", toPreviewCopyActionModel(binding.copyAction)},
                {"novaInitialHostFocusTarget", toQString(snapshot.selectedHostId)},
            });
            if (!engine.rootObjects().isEmpty())
                QMetaObject::invokeMethod(engine.rootObjects().first(), "applyLibrarySnapshot");
            const QString capture = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-capture"));
            if (!capture.isEmpty() && !engine.rootObjects().isEmpty()) {
                if (auto* window = qobject_cast<QQuickWindow*>(engine.rootObjects().first()))
                    QTimer::singleShot(300, window, [window, capture] { captureFrontendSmokeFrame(window, capture); });
            }
        });

    // --handoff-game "<title>" opens the title on the selected live host at
    // once and reports how Moonlight ended, for a headless proof with either a
    // real Moonlight or NOVA_DECK_MOONLIGHT_BIN pointing at a recorder.
    // Exit codes: 0 launched and exited, 3 never launched, 4 still running at the deadline.
    const QString handoffGame = stringArgumentAfter(appArguments, QStringLiteral("--handoff-game"));
    if (!handoffGame.isEmpty()) {
        const int waitMs = intArgumentAfter(appArguments, QStringLiteral("--handoff-wait-ms"), 20000);
        const QString hostId = liveSnapshot ? QString::fromStdString(liveSnapshot->selectedHostId) : QString();
        const auto printReport = [&handoffBridge]() {
            const auto report = handoffBridge.state();
            std::cout << "nova-deck handoff: phase=" << report.value("phase").toString().toStdString()
                      << " copy=\"" << report.value("copy").toString().toStdString() << "\""
                      << " session=\"" << report.value("sessionCopy").toString().toStdString() << "\"" << std::endl;
            return report;
        };
        handoffBridge.launchImmediately(hostId, handoffGame, appArguments.contains(QStringLiteral("--handoff-windowed")));
        QElapsedTimer deadline;
        deadline.start();
        // Wait for the child to reach a terminal state, or the deadline. The
        // timed processEvents overload never waits, so sleep between passes.
        while (deadline.elapsed() < waitMs) {
            QCoreApplication::processEvents();
            QThread::msleep(100);
            const auto phase = handoffBridge.state().value("phase").toString();
            if (!handoffBridge.launched() || phase == QStringLiteral("exited") || phase == QStringLiteral("failed-to-start")) {
                break;
            }
        }
        const auto report = printReport();
        std::cout << "nova-deck handoff: launcher (backend only): " << handoffBridge.launcherNotesForBackendOnly().toStdString() << std::endl;
        if (const auto tail = handoffBridge.outputTailForBackendOnly(); !tail.isEmpty()) {
            std::cout << "nova-deck handoff: moonlight output tail (backend only):\n" << tail.toStdString() << std::endl;
        }
        if (!handoffBridge.launched() || report.value("phase").toString() == QStringLiteral("failed-to-start")) {
            return 3;
        }
        return handoffBridge.running() ? 4 : 0;
    }
    engine.rootContext()->setContextProperty("novaBackendPreview", &backendPreview);
    engine.rootContext()->setContextProperty("novaLocalClipboard", &localClipboard);
    engine.rootContext()->setContextProperty("novaGamepad", &gamepadBridge);
    engine.rootContext()->setContextProperty("novaInitialHostFocusTarget", toQString(nova::deck::initialHostFocusTarget(launchPreviewHosts)));
    engine.rootContext()->setContextProperty("novaEmptyHostFocusTarget", toQString(nova::deck::initialHostFocusTarget(nova::deck::emptyHostListState())));

    const bool smokeExit = appArguments.contains("--smoke-exit");
    const QString frontendSmokeCapturePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-capture"));
    const QString graphicsStatePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-graphics-state"));
    const QString librarySmokeStatePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-library-state"));
    const QString librarySmokeQuitPath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-quit-file"));
    const QString librarySmokeQuitToken = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-quit-token"));
    const bool controlledLibrarySmoke = frontendSmokeExitAfterMs > 0 && !librarySmokeStatePath.isEmpty()
        && !librarySmokeQuitPath.isEmpty() && !librarySmokeQuitToken.isEmpty();
    // Test-only observation: a request reaching a fixture is not proof that Qt
    // consumed its reply and published the refreshed library. Count completion
    // at the controller's existing automatic-result boundary instead.
    auto librarySmokeRefresh = std::make_shared<QVariantMap>(QVariantMap{
        {"completed", 0}, {"successful", 0}, {"host", QString{}}, {"destination", QString{}},
    });
    if (controlledLibrarySmoke) {
        QObject::connect(&libraryRefresh, &nova::deck::runtime::DeckLibraryController::stateChanged,
            &app, [&libraryRefresh, librarySmokeRefresh] {
                const auto state = libraryRefresh.state();
                if (libraryRefresh.busy() || !state.value("automatic").toBool()) return;
                (*librarySmokeRefresh)["completed"] = librarySmokeRefresh->value("completed").toInt() + 1;
                if (!state.value("failed").toBool()) {
                    (*librarySmokeRefresh)["successful"] = librarySmokeRefresh->value("successful").toInt() + 1;
                }
                (*librarySmokeRefresh)["host"] = toQString(libraryRefresh.snapshot().selectedHostId);
                (*librarySmokeRefresh)["destination"] = state.value("destinationId");
            });
    }
    const QString backendDtoInteractionSmokePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-backend-dto-interactions"));
    const QString backendReadOnlyStateMatrixSmokePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-readonly-state-matrix"));
    const QString expandedDiagnosticsFrameSmokePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-expanded-diagnostics-frame"));
    const QString expandedDiagnosticsCapturePath = stringArgumentAfter(appArguments, QStringLiteral("--frontend-smoke-expanded-diagnostics-capture"));

    QObject::connect(
        &engine,
        &QQmlApplicationEngine::objectCreationFailed,
        &app,
        []() { QCoreApplication::exit(-1); },
        Qt::QueuedConnection
    );
    QObject::connect(
        &engine,
        &QQmlApplicationEngine::objectCreated,
        &app,
        [smokeExit, frontendSmokeExitAfterMs, frontendSmokeCapturePath, graphicsStatePath, librarySmokeStatePath, controlledLibrarySmoke, librarySmokeQuitPath, librarySmokeQuitToken, librarySmokeRefresh, backendDtoInteractionSmokePath, backendReadOnlyStateMatrixSmokePath, expandedDiagnosticsFrameSmokePath, expandedDiagnosticsCapturePath, &app, &productPreviewPipeline, &nativeSession, &displayCapabilities, &desktopInput, &windowController](QObject *object) {
            if (object != nullptr) {
                displayCapabilities.watchWindow(qobject_cast<QWindow*>(object));
                desktopInput.watchWindow(qobject_cast<QWindow*>(object), object);
                windowController.watchWindow(qobject_cast<QWindow*>(object));
                if (auto* window = qobject_cast<QQuickWindow*>(object); window && !graphicsStatePath.isEmpty()) {
                    // Observe the actual render thread, where a context must be
                    // current for DMA-BUF import. A configured backend alone is
                    // not proof that Qt selected the required EGL integration.
                    QObject::connect(window, &QQuickWindow::beforeRendering, window,
                        [window, graphicsStatePath, written = false]() mutable {
                            if (written) return;
                            const QJsonObject state{
                                {"openGl", window->rendererInterface()->graphicsApi() == QSGRendererInterface::OpenGL},
                                {"vulkan", window->rendererInterface()->graphicsApi() == QSGRendererInterface::Vulkan},
                                {"eglDisplayCurrent", eglGetCurrentDisplay() != EGL_NO_DISPLAY},
                                {"eglContextCurrent", eglGetCurrentContext() != EGL_NO_CONTEXT},
                            };
                            QSaveFile file(graphicsStatePath);
                            if (file.open(QIODevice::WriteOnly)) {
                                file.write(QJsonDocument(state).toJson(QJsonDocument::Compact));
                                written = file.commit();
                            }
                        }, Qt::DirectConnection);
                }
                auto* nativeSurface = dynamic_cast<nova::deck::stream::DeckQtQuickRhiVaapiItem*>(
                    object->findChild<QObject*>("nova-native-stream-surface"));
                nativeSession.setSurface(nativeSurface);
                if (nativeSession.enabled()) {
                    if (!nativeSurface) {
                        qCritical("Native preview surface is missing");
                        QCoreApplication::exit(1);
                        return;
                    }
                    qInfo("Nova Linux native preview surface attached; waiting for an explicit start");
                }
                QObject* previewSurfaceObject = object->findChild<QObject*>("nova-product-preview-surface");
                if (auto* previewSurface = dynamic_cast<nova::deck::stream::DeckQtQuickRhiVaapiItem*>(previewSurfaceObject)) {
                    productPreviewPipeline.attachBorrowedSink(previewSurface);
                    QObject::connect(previewSurface, &QObject::destroyed, &app, [&productPreviewPipeline]() {
                        productPreviewPipeline.attachBorrowedSink(nullptr);
                    });
                    qInfo().noquote() << "Nova Linux product preview fixture pump"
                                      << "decoded-frame-sink-attached"
                                      << "product preview surface is attached; waiting for a real decoded hardware frame from the Deck media adapter before reporting render readiness";
                } else {
                    qInfo().noquote() << "Nova Linux product preview fixture pump"
                                      << "deck-target-unavailable"
                                      << "product preview surface object was not created by QML";
                }
            }
            if (!frontendSmokeCapturePath.isEmpty() && object != nullptr) {
                if (auto* window = qobject_cast<QQuickWindow*>(object)) {
                    QTimer::singleShot(1000, window, [window, frontendSmokeCapturePath]() {
                        captureFrontendSmokeFrame(window, frontendSmokeCapturePath);
                    });
                } else {
                    qWarning().noquote() << "Nova Linux frontend smoke capture failed: root object is not a QQuickWindow";
                }
            }
            if (!librarySmokeStatePath.isEmpty() && object != nullptr) {
                // Optional local UI observation for actual-window regressions.
                // Only the public QML selection/focus state enters this file.
                auto* timer = new QTimer(object);
                QObject::connect(timer, &QTimer::timeout, object, [object, librarySmokeStatePath,
                    controlledLibrarySmoke, librarySmokeQuitPath, librarySmokeQuitToken, librarySmokeRefresh] {
                    QVariant state;
                    if (!QMetaObject::invokeMethod(object, "libraryInteractionState", Q_RETURN_ARG(QVariant, state))) return;
                    auto observed = state.toMap();
                    if (controlledLibrarySmoke) observed.insert("smokeRefresh", *librarySmokeRefresh);
                    QSaveFile file(librarySmokeStatePath);
                    if (file.open(QIODevice::WriteOnly)) {
                        file.write(QJsonDocument::fromVariant(observed).toJson(QJsonDocument::Compact));
                        file.commit();
                    }
                    if (controlledLibrarySmoke) {
                        QFile request(librarySmokeQuitPath);
                        if (!request.open(QIODevice::ReadOnly)) return;
                        // Ignore stale, partial or oversized requests. Each test
                        // process must prove receipt of its own PID/token pair.
                        if (request.size() > 1024) return;
                        const auto document = QJsonDocument::fromJson(request.readAll());
                        if (!document.isObject()) return;
                        const auto message = document.object();
                        if (message.value("pid").toDouble(-1) != QCoreApplication::applicationPid()
                            || message.value("token").toString() != librarySmokeQuitToken) return;
                        std::cout << "NOVA_DECK_SMOKE_QUIT_ACCEPTED " << librarySmokeQuitToken.toStdString() << std::endl;
                        QCoreApplication::quit();
                    }
                });
                timer->start(50);
            }
            if (!backendDtoInteractionSmokePath.isEmpty() && object != nullptr) {
                QTimer::singleShot(500, object, [object, backendDtoInteractionSmokePath]() {
                    writeBackendDtoInteractionSmokeArtifact(object, backendDtoInteractionSmokePath);
                });
            }
            if (!backendReadOnlyStateMatrixSmokePath.isEmpty() && object != nullptr) {
                QTimer::singleShot(650, object, [object, backendReadOnlyStateMatrixSmokePath]() {
                    writeBackendReadOnlyStateMatrixSmokeArtifact(object, backendReadOnlyStateMatrixSmokePath);
                });
            }
            if (!expandedDiagnosticsFrameSmokePath.isEmpty() && object != nullptr) {
                QTimer::singleShot(1300, object, [object, expandedDiagnosticsFrameSmokePath]() {
                    writeExpandedDiagnosticsFrameSmokeArtifact(object, expandedDiagnosticsFrameSmokePath);
                });
            }
            if (!expandedDiagnosticsCapturePath.isEmpty() && object != nullptr) {
                if (auto* window = qobject_cast<QQuickWindow*>(object)) {
                    QTimer::singleShot(1700, window, [window, expandedDiagnosticsCapturePath]() {
                        captureFrontendSmokeFrame(window, expandedDiagnosticsCapturePath);
                    });
                } else {
                    qWarning().noquote() << "Nova Linux expanded diagnostics capture failed: root object is not a QQuickWindow";
                }
            }
            if (frontendSmokeExitAfterMs > 0 && object != nullptr) {
                QTimer::singleShot(frontendSmokeExitAfterMs, object, [] {
                    std::cout << "NOVA_DECK_SMOKE_SHUTDOWN_V1 watchdog-delivered" << std::endl;
                    QCoreApplication::quit();
                });
                return;
            }
            if (smokeExit && object != nullptr) {
                QTimer::singleShot(0, object, [] { QCoreApplication::quit(); });
            }
        },
        Qt::QueuedConnection
    );

    engine.loadFromModule("Nova.Deck", "Main");

    const int eventLoopResult = app.exec();
    if (frontendSmokeExitAfterMs > 0)
        std::cout << "NOVA_DECK_SMOKE_SHUTDOWN_V1 event-loop-returned result=" << eventLoopResult << std::endl;
    const bool manageRequested = !engine.rootObjects().isEmpty() &&
        engine.rootObjects().first()->property("managePcsRequested").toBool();
    gameShortcuts.shutdown();
    gameTools.setPreviewPublisher({});
    return standalone && manageRequested && !nativeSession.busy() ? 73 : eventLoopResult;
}

int main(int argc, char *argv[]) {
    bool vulkanStream = false;
    for (int i = 1; i < argc; ++i)
        if (std::string_view(argv[i]) == "--experimental-vulkan-stream") vulkanStream = true;
#ifndef NOVA_DECK_VULKAN_STREAM
    if (vulkanStream) { std::cerr << "This build does not include the experimental Vulkan stream UI.\n"; return 2; }
#endif
    for (int i = 1; i < argc; ++i) {
        if (std::string_view(argv[i]) == "--register-steam-shortcut") {
            QCoreApplication app(argc, argv);
            return registerSteamShortcutCommand(QCoreApplication::arguments());
        }
    }
    // The SDR video presenter imports VAAPI DMA-BUFs through EGL. On X11 Qt
    // otherwise prefers GLX, which renders the library but leaves decoded video
    // without a usable EGL context. Choose this before Qt creates any window;
    // Wayland ignores the XCB setting, and explicit test/backend overrides stay.
    if (qEnvironmentVariableIsEmpty("QT_XCB_GL_INTEGRATION")) qputenv("QT_XCB_GL_INTEGRATION", "xcb_egl");
    if (vulkanStream) {
        qputenv("QSG_RHI_BACKEND", "vulkan");
        QQuickWindow::setGraphicsApi(QSGRendererInterface::Vulkan);
    } else if (qEnvironmentVariableIsEmpty("QSG_RHI_BACKEND")) qputenv("QSG_RHI_BACKEND", "opengl");
    QGuiApplication app(argc, argv);
    QCoreApplication::setOrganizationName(QStringLiteral("Nova"));
    // Keep the existing settings namespace so upgrades retain preferences.
    QCoreApplication::setApplicationName(QStringLiteral("NovaDeck"));
    QGuiApplication::setApplicationDisplayName(QStringLiteral("Nova Linux"));
#ifdef NOVA_DECK_VERSION
    // A support report names this version; a build without it reports local-preview.
    QCoreApplication::setApplicationVersion(QStringLiteral(NOVA_DECK_VERSION));
#endif
    qmlRegisterType<nova::deck::stream::DeckQtQuickRhiVaapiItem>("Nova.Deck.Stream", 0, 1, "DeckVaapiPreviewSurface");
    auto arguments = QCoreApplication::arguments();
    for (;;) {
        const int result = runDeck(app, arguments);
        if (result != 73) return result;
        // Destroy the old library/session before management; reload the saved
        // identity on return so removed hosts cannot retain launch authority.
        arguments.removeAll("--pair");
        if (!arguments.contains("--standalone")) arguments.append("--standalone");
        if (!arguments.contains("--manage-pcs")) arguments.append("--manage-pcs");
    }
}

#include "main.moc"
