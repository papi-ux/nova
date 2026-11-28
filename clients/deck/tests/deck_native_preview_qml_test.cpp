#include "runtime/deck_host_settings.h"
#include "deck_host_settings_fixture.h"
#include "deck_game_tools_fixture.h"
#include <atomic>
#include <QDateTime>
#include <QTemporaryDir>
#include "stream/deck_stream_media_adapters.h"
#include "runtime/deck_play_settings.h"
#include "runtime/deck_display_capabilities.h"
#include "polaris/deck_doctor.h"
#include "deck_doctor_fixture.h"
#include "runtime/deck_doctor_actions.h"
#include <QJsonDocument>
#include <QJsonArray>
#include <QJsonObject>
#include <QFile>

#include <QDir>
#include <QGuiApplication>
#include <QKeyEvent>
#include <QMouseEvent>
#include <QQmlComponent>
#include <QQmlContext>
#include <QQmlEngine>
#include <QQuickWindow>
#include <QSemaphore>
#include <QThread>
#include <QTemporaryDir>
#include <QVariantMap>

#include <cstdlib>
#include <array>
#include <iostream>

#include "deck_preview_fixture.h"

namespace {
// Sample only at explicit key checkpoints. Signal callbacks count notifications;
// they neither process events nor schedule work. Serialize only on first failure.
class SyncEvidence;
SyncEvidence* syncEvidence = nullptr;
class SyncEvidence final : public QObject {
public:
    SyncEvidence(QQuickWindow& window, PreviewSession& session,
        nova::deck::runtime::DeckHostSettingsController& controller, QQuickItem* match)
        : window_(window), session_(session), controller_(controller) {
        for (auto* item = match; item; item = item->parentItem()) {
            if (item->metaObject()->indexOfProperty("canSend") >= 0) { actions_ = item; break; }
        }
        connect(&controller_, &nova::deck::runtime::DeckHostSettingsController::stateChanged,
            this, [this] { ++stateChanges_; });
        connect(&session_, &PreviewSession::hudChanged, this, [this] { ++hudChanges_; });
        syncEvidence = this;
    }
    ~SyncEvidence() override { syncEvidence = nullptr; }
    QQuickItem* actions() const { return actions_; }
    void record(const char* point, int code, bool accepted = false) {
        auto& sample = samples_[serial_++ % samples_.size()];
        const auto state = controller_.state();
        sample = {point, code, accepted, session_.syncWrites, session_.syncCalls, session_.syncClear,
            controller_.busy(), actions_ && actions_->property("ready").toBool(),
            actions_ && actions_->property("canSend").toBool(), actions_ && actions_->property("canClear").toBool(),
            state.value("phase").toString(), state.value("profileState").toString(),
            window_.activeFocusItem() ? window_.activeFocusItem()->objectName() : QString{}, stateChanges_, hudChanges_};
    }
    void dump() const {
        QJsonArray samples;
        const auto begin = serial_ > samples_.size() ? serial_ - samples_.size() : 0;
        for (auto i = begin; i < serial_; ++i) {
            const auto& s = samples_[i % samples_.size()];
            samples.append(QJsonObject{{"serial", int(i)}, {"point", s.point}, {"key", s.code}, {"accepted", s.accepted},
                {"writes", s.writes}, {"calls", s.calls}, {"clear", s.clear}, {"busy", s.busy},
                {"ready", s.ready}, {"canSend", s.canSend}, {"canClear", s.canClear},
                {"phase", s.phase}, {"profileState", s.profileState}, {"focus", s.focus},
                {"stateChanges", s.stateChanges}, {"hudChanges", s.hudChanges}});
        }
        const QJsonObject value{{"writes", session_.syncWrites}, {"calls", session_.syncCalls}, {"clear", session_.syncClear},
            {"host", session_.syncHost}, {"display", session_.syncDisplay}, {"bitrate", session_.syncBitrate},
            {"review", QJsonObject::fromVariantMap(session_.syncReview)},
            {"controller", QJsonObject::fromVariantMap(controller_.state())},
            {"live", QJsonObject::fromVariantMap(session_.tuning)}, {"windowActive", window_.isActive()},
            {"actionsFound", actions_ != nullptr}, {"keys", samples}};
        std::cerr << "NOVA_SYNC_FIRST_FAILURE " << QJsonDocument(value).toJson(QJsonDocument::Compact).constData() << std::endl;
    }
private:
    struct Sample {
        const char* point = ""; int code = 0; bool accepted = false;
        int writes = 0, calls = 0; bool clear = false, busy = false, ready = false, canSend = false, canClear = false;
        QString phase, profileState, focus; int stateChanges = 0, hudChanges = 0;
    };
    QQuickWindow& window_;
    PreviewSession& session_;
    nova::deck::runtime::DeckHostSettingsController& controller_;
    QQuickItem* actions_ = nullptr;
    std::array<Sample, 16> samples_{};
    std::size_t serial_ = 0;
    int stateChanges_ = 0, hudChanges_ = 0;
};
void require(bool ok, const char* message) {
    // Failed assertions may leave Qt rendering threads active. Terminate the
    // isolated fixture directly; success still exercises normal object teardown.
    if (!ok) {
        std::cerr << message << '\n';
        if (syncEvidence) syncEvidence->dump();
        std::_Exit(1);
    }
}
void settle() {
    for (int tick = 0; tick < 10; ++tick) {
        QCoreApplication::processEvents();
        QThread::msleep(10);
    }
}
void key(QQuickWindow& window, int code) {
    QKeyEvent press(QEvent::KeyPress, code, Qt::NoModifier);
    QKeyEvent release(QEvent::KeyRelease, code, Qt::NoModifier);
    if (syncEvidence) syncEvidence->record("before-press", code);
    QCoreApplication::sendEvent(&window, &press);
    if (syncEvidence) syncEvidence->record("after-press", code, press.isAccepted());
    QCoreApplication::sendEvent(&window, &release);
    if (syncEvidence) syncEvidence->record("after-release", code, release.isAccepted());
    settle();
    if (syncEvidence) syncEvidence->record("after-settle", code);
}
void focused(QQuickWindow& window, QObject* expected, const char* message) {
    require(window.activeFocusItem() == expected, message);
}
QQuickItem* visualChild(QQuickItem* item, const QString& name) {
    if (item->objectName() == name) return item;
    for (auto* child : item->childItems()) if (auto* found = visualChild(child, name)) return found;
    return nullptr;
}
// The full audio warning has its own painted line below the compact connection copy:
// visible, unelided, at its full wrapped height, and inside the Command Center
// viewport when the column is at its top.
void requireAudioWarning(QObject* root, const QString& expected) {
    auto* warning = root->findChild<QQuickItem*>("native-stream-audio-warning");
    auto* connection = root->findChild<QQuickItem*>("native-stream-connection-copy");
    auto* scroll = root->findChild<QQuickItem*>("native-command-center-scroll");
    require(warning && connection && scroll, "Command Center audio warning controls missing");
    scroll->setProperty("contentY", 0.0); settle();
    require(warning->isVisible() && warning->property("text").toString() == expected, "Command Center hid or rewrote the audio warning");
    require(!connection->property("text").toString().contains(expected), "audio warning still shared the elided connection line");
    require(!warning->property("truncated").toBool() && warning->property("lineCount").toInt() >= 1 &&
        warning->height() + 0.5 >= warning->property("contentHeight").toReal(), "audio warning was elided or clipped");
    const qreal top = warning->mapToItem(scroll, QPointF(0, 0)).y();
    require(top >= 0 && top + warning->height() <= scroll->height() + 0.5, "audio warning fell outside the Command Center viewport");
    require(connection->mapToItem(scroll, QPointF(0, connection->height())).y() <= top + 0.5, "audio warning overlapped the connection copy");
    require(warning->width() > 0 && warning->width() <= scroll->width() + 0.5, "audio warning escaped the Command Center width");
}
} // namespace

int main(int argc, char** argv) {
    QTemporaryDir qmlSettings;
    qputenv("XDG_CONFIG_HOME", qmlSettings.path().toUtf8());
    QGuiApplication app(argc, argv);
    QCoreApplication::setOrganizationName("NovaDeckTests");
    QCoreApplication::setApplicationName("NativePreview");
    qmlRegisterType<nova::deck::stream::DeckQtQuickRhiVaapiItem>(
        "Nova.Deck.Stream", 0, 1, "DeckVaapiPreviewSurface");
    PreviewSession session;
    PreviewPlayers players(session);
    QTemporaryDir directory;
    nova::deck::runtime::DeckPlaySettings settings(directory.filePath("play.ini"));
    settings.setVideoDecodeSupport({.h264 = {4096, 4096}, .hevc = {1920, 1200}});
    double reportedRefresh = 60;
    nova::deck::runtime::DeckDisplayCapabilities display([&](QScreen*) { return reportedRefresh; });
    QQmlEngine engine;
    engine.rootContext()->setContextProperty("testSession", &session);
    engine.rootContext()->setContextProperty("testPlayers", &players);
    engine.rootContext()->setContextProperty("testSettings", &settings);
    engine.rootContext()->setContextProperty("testDisplay", &display);
    QQmlComponent component(&engine);
    const QByteArray imports = "import QtQuick\nimport QtQuick.Controls\nimport \"" +
        QUrl::fromLocalFile(NOVA_DECK_QML_DIRECTORY).toEncoded() + "\"\n";
    component.setData(imports + R"(
        ApplicationWindow {
            width: 1280; height: 800; visible: true
            title: "Nova native controls test"
            property bool relativeAvailable:true
            QtObject { id:input; property var mouseState:({available:relativeAvailable, active:false, pending:false, error:""}) }
            function largeText() { NovaTheme.setFontScale(1.3) }
            Button { id: library; objectName: "library"; text: "Library"; focus: true }
            NativeStreamPreview {
                id: preview
                desktopInput: input
                inputHub: testPlayers
                session: testSession
                settingsProvider: testSettings
                displayCapabilities: testDisplay.state
                hostId: "fixture-host"; gameId: "fixture-game"
                hostName: "Living Room PC"; gameTitle: "Moonlit Harbor"
                onClosed: library.forceActiveFocus()
            }
            Component.onCompleted: preview.open()
        }
    )", QUrl());
    require(component.isReady(), qPrintable(component.errorString()));
    std::unique_ptr<QObject> root(component.create());
    require(root != nullptr, qPrintable(component.errorString()));
    auto* window = qobject_cast<QQuickWindow*>(root.get());
    require(window != nullptr, "missing preview window");
    display.watchWindow(window);
    window->requestActivate();
    settle();
    auto* preview = root->findChild<QObject*>("native-stream-preview");
    auto* primary = root->findChild<QQuickItem*>("native-preview-action");
    auto* end = root->findChild<QQuickItem*>("native-end-action");
    auto* disconnect = root->findChild<QQuickItem*>("native-disconnect-action");
    auto* resumeReturn = root->findChild<QQuickItem*>("native-resume-return");
    auto* confirmation = root->findChild<QObject*>("native-end-confirmation");
    auto* stay = root->findChild<QQuickItem*>("native-end-stay");
    auto* confirmEnd = root->findChild<QQuickItem*>("native-end-confirm");
    auto* controls = root->findChild<QQuickItem*>("native-show-controls");
    auto* library = root->findChild<QQuickItem*>("library");
    require(preview && primary && end && disconnect && resumeReturn && confirmation && stay && confirmEnd && controls && library, "missing production preview controls");
    const auto screenshot = [&](const char* name) {
        if (argc < 2 || argv[1][0] == '-') return;
        require(QDir().mkpath(QString::fromLocal8Bit(argv[1])), "cannot create capture directory");
        require(window->grabWindow().save(QDir(QString::fromLocal8Bit(argv[1])).filePath(name)),
                "cannot save preview capture");
    };
    focused(*window, primary, "review must focus Play");
    require(primary->property("text") == "Play" && session.starts == 0, "review launched automatically");
#ifdef NOVA_DECK_BUILD_PYROWAVE
    if (app.arguments().contains("--pyrowave-sdr-choice")) {
        QMetaObject::invokeMethod(preview, "close"); settle();
        game_tools_fixture::Host host;
        nova::deck::runtime::DeckGameTools tools;
        host.profileRequestsHdr = true;
        // The catalog on hosts in #560 exceeds older clients' reason limit.
        // Its independently authenticated game-specific prediction still works.
        host.longModeExplanation = true;
        host.hold = true;
        tools.setTarget("host", host.resolver());
        settings.setVideoDecodeSupport({.h264 = {4096, 4096}, .pyrowave = {1920, 1200}});
        require(settings.saveChoice("host", "game", {{"videoCodec","pyrowave"}}), "cannot save PyroWave selection");
        const auto saved = settings.load("host", "game");
        preview->setProperty("hostId", "host"); preview->setProperty("gameId", "game");
        preview->setProperty("gameTools", QVariant::fromValue(&tools));
        preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"pyrowave", true}});
        preview->setProperty("autoStartRequested", true);
        QMetaObject::invokeMethod(preview, "open"); settle();
        require(tools.busy() && !primary->isEnabled() && !session.starts, "checking plan allowed an automatic Play");
        host.hold = false;
        auto* reason = root->findChild<QQuickItem*>("play-setup-pyrowave-notice");
        auto* summary = root->findChild<QQuickItem*>("play-setup-stream-summary");
        const auto ready = [&] { return primary->isEnabled() && !tools.busy() && !preview->property("autoStartRequested").toBool(); };
        for (int i = 0; i < 50 && !ready(); ++i) settle();
        require(ready() && reason->isVisible() && reason->property("text").toString().contains("Private Stream captures") &&
            primary->property("text") == "Use PyroWave in SDR for this launch" && !session.starts, "missing reason or automatic SDR consent");
        require(summary->isVisible() && summary->property("text") == "PyroWave · SDR · 1280 × 800 · 60 fps", "wrong selected stream summary");
        screenshot("pyrowave-profile-choice-1280.png");
        window->resize(960, 600); QMetaObject::invokeMethod(root.get(), "largeText"); settle();
        screenshot("pyrowave-profile-choice-large-960.png");
        primary->forceActiveFocus(); key(*window, Qt::Key_Return);
        require(session.starts == 1 && session.confirmedPyrowaveSdr && session.selectedConfiguration.value("videoCodec") == "pyrowave"
            && settings.load("host", "game") == saved, "one-launch consent changed or saved game settings");
        QMetaObject::invokeMethod(preview, "close"); settle();
        session.transition("stopped", false, "Stream ended.");
        host.profileRequestsHdr = false;
        QMetaObject::invokeMethod(preview, "open");
        for (int i = 0; i < 50 && (!ready() || primary->property("text") != "Play"); ++i) settle();
        require(ready() && primary->property("text") == "Play" && !reason->isVisible(), "missing host evidence repeated SDR choice");
        primary->forceActiveFocus(); key(*window, Qt::Key_Return);
        require(session.starts == 2 && !session.confirmedPyrowaveSdr && settings.load("host", "game") == saved,
            "later ordinary Play inherited the one-launch choice");
        QMetaObject::invokeMethod(preview, "close"); settle();
        preview->setProperty("gameTools", QVariant::fromValue<QObject*>(nullptr));
        return 0;
    }
#endif
    if (app.arguments().contains("--hud-focus-order")) {
        std::cout << "[RUN] NovaHUD Down order and activation boundaries" << std::endl;
        session.transition("active", true, "Game is active.");
        preview->setProperty("attempted", true);
        session.showControls(); settle();
        auto* hudAction = root->findChild<QQuickItem*>("native-hud-settings");
        auto* bitrateAction = root->findChild<QQuickItem*>("native-live-bitrate");
        auto* tuning = root->findChild<QQuickItem*>("native-live-tuning");
        auto* doctor = root->findChild<QQuickItem*>("native-doctor");
        auto* bitratePopup = root->findChild<QObject*>("live-bitrate-popup");
        require(hudAction && bitrateAction && tuning && doctor && bitratePopup, "missing HUD focus controls");
        // Exercise both real presentation rows with the same session feedback.
        QQmlComponent syncComponent(&engine);
        syncComponent.setData(imports + R"(
            SessionSyncActions { session: testSession; profileState: ({}) }
        )", QUrl());
        std::unique_ptr<QObject> syncActions(syncComponent.create());
        require(syncActions != nullptr, qPrintable(syncComponent.errorString()));
        auto* syncTuning = syncActions->findChild<QQuickItem*>("sync-live-tuning");
        require(syncTuning, "missing real Sync tuning row");
        const auto checkTuningCopy = [&](const QVariantMap& status, const char* expected) {
            session.tuning = status; emit session.hudChanged(); settle();
            const QString text = "Live Tuning · " + QString::fromUtf8(expected);
            require(tuning->property("text") == text, "Command Center conflated unknown and reported tuning state");
            require(syncTuning->property("text") == text, "Sync conflated unknown and reported tuning state");
        };
        std::cout << "[RUN] Live Tuning row vocabulary" << std::endl;
        checkTuningCopy({}, "Unknown");
        checkTuningCopy({{"hostFresh", true}, {"tuningKnown", false}}, "Unknown");
        checkTuningCopy({{"hostFresh", true}, {"tuningKnown", false}, {"tuningStateCopy", "Unknown"}}, "Unknown");
        checkTuningCopy({{"hostFresh", false}, {"tuningKnown", true}, {"tuningStateCopy", "On"}}, "Unknown");
        for (const char* reported : {"Unavailable", "On", "Off for this stream"})
            checkTuningCopy({{"hostFresh", true}, {"tuningKnown", true}, {"tuningStateCopy", reported}}, reported);
        checkTuningCopy({{"hostFresh", true}, {"tuningBusy", true}, {"tuningStateCopy", "On"}}, "Saving…");
        session.tuning = {{"hostRefreshing", true}}; emit session.hudChanged(); settle();
        require(tuning->property("text") == "Live Tuning · Refreshing…" &&
            syncTuning->property("text") == "Live Tuning · Unknown", "refresh changed the existing row progress vocabulary");
        require(session.tuningWrites == 0 && session.bitrateWrites == 0 && session.stops == 0 && session.disconnects == 0,
            "tuning vocabulary observation changed host or stream state");
        std::cout << "[OK] Live Tuning row vocabulary" << std::endl;
        auto* toggle = bitratePopup->findChild<QQuickItem*>("stream-details-host-tuning");
        auto* confirm = bitratePopup->findChild<QQuickItem*>("stream-details-tuning-confirm");
        auto* confirmation = bitratePopup->findChild<QObject*>("stream-details-tuning-confirmation");
        require(toggle && confirm && confirmation, "shared details confirmation controls missing");
        const QVariantMap ready{{"hostFresh", true}, {"tuningReviewVersion", "review-1"}, {"canTune", true},
            {"tuningKnown", true}, {"tuningEnabled", false}, {"canSetBitrate", true},
            {"appliedBitrateKbps", 20000}, {"requestedBitrateKbps", 20000},
            {"bitrateUnitsMode", "request"}, {"maximumBitrateKbps", 300000}};
        session.tuning = ready; emit session.hudChanged(); settle();
        hudAction->forceActiveFocus(); settle(); key(*window, Qt::Key_Down);
        focused(*window, bitrateAction, "NovaHUD Down must reach Bitrate before Live Tuning");
        key(*window, Qt::Key_Return);
        require(bitratePopup->property("opened").toBool() && bitratePopup->property("bitratePage").toBool()
            && session.tuningWrites == 0 && session.bitrateWrites == 0, "direct Bitrate did not open shared details safely");
        require(QMetaObject::invokeMethod(preview, "leave"), "cannot leave bitrate details"); settle();
        focused(*window, bitrateAction, "bitrate Back lost its row");
        key(*window, Qt::Key_Down); focused(*window, tuning, "second Down must reach Live Tuning");
        key(*window, Qt::Key_Down); focused(*window, doctor, "Live Tuning Down must reach Doctor");
        key(*window, Qt::Key_Up); focused(*window, tuning, "Doctor Up must return to Live Tuning");
        key(*window, Qt::Key_Return);
        require(bitratePopup->property("opened").toBool() && !bitratePopup->property("bitratePage").toBool()
            && session.tuningWrites == 0, "first Live Tuning activation mutated the host");
        toggle->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
        require(confirmation->property("opened").toBool() && session.tuningWrites == 0,
            "host toggle skipped deliberate confirmation");
        require(QMetaObject::invokeMethod(preview, "leave"), "confirmation Back missing"); settle();
        require(!confirmation->property("opened").toBool() && bitratePopup->property("opened").toBool(), "Back skipped confirmation parent");
        focused(*window, toggle, "confirmation Back lost toggle focus");
        key(*window, Qt::Key_Return);
        session.tuning["tuningReviewVersion"] = "review-2"; emit session.hudChanged(); settle();
        confirm->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
        require(session.tuningWrites == 0 && confirmation->property("opened").toBool(), "replaced review retained mutation authority");
        QMetaObject::invokeMethod(preview, "leave"); settle();
        toggle->forceActiveFocus(); key(*window, Qt::Key_Return);
        confirm->forceActiveFocus(); settle(); key(*window, Qt::Key_Return); key(*window, Qt::Key_Return);
        require(session.tuningWrites == 1 && session.tuningRequested && session.bitrateWrites == 0,
            "explicit fresh host confirmation did not send exactly one request");
        QMetaObject::invokeMethod(preview, "leave"); settle(); focused(*window, tuning, "details Back lost its Live Tuning origin");
        key(*window, Qt::Key_Up); focused(*window, bitrateAction, "Live Tuning Up lost Bitrate");
        key(*window, Qt::Key_Up); focused(*window, hudAction, "Bitrate Up lost NovaHUD");
        // Information remains reachable in read-only, unsupported, unknown and stale states.
        for (const QVariantMap unavailable : {QVariantMap{}, QVariantMap{{"hostRefreshing", true}},
                QVariantMap{{"hostFresh", true}, {"canTune", false}, {"canSetBitrate", false}},
                QVariantMap{{"hostFresh", false}, {"canTune", true}, {"canSetBitrate", true}}}) {
            session.tuning = unavailable; emit session.hudChanged(); settle();
            hudAction->forceActiveFocus(); key(*window, Qt::Key_Down);
            focused(*window, bitrateAction, "unavailable writes hid read-only Bitrate details");
            key(*window, Qt::Key_Return);
            require(bitratePopup->property("opened").toBool(), "missing feedback blocked explanatory details");
            focused(*window, bitratePopup->findChild<QQuickItem*>("stream-details-bitrate"), "read-only details did not focus an enabled tab");
            auto* apply = bitratePopup->findChild<QQuickItem*>("live-bitrate-apply");
            apply->forceActiveFocus(); key(*window, Qt::Key_Return);
            require(session.bitrateWrites == 0, "stale or unavailable bitrate callback wrote");
            QMetaObject::invokeMethod(preview, "leave"); settle();
            key(*window, Qt::Key_Down); focused(*window, tuning, "read-only traversal lost Live Tuning");
            key(*window, Qt::Key_Return); toggle->forceActiveFocus(); key(*window, Qt::Key_Return);
            require(!confirmation->property("opened").toBool() && session.tuningWrites == 1, "unavailable host callback gained authority");
            QMetaObject::invokeMethod(preview, "leave"); settle();
        }
        require(session.tuningWrites == 1 && session.bitrateWrites == 0 && session.controlsVisible(),
            "focus traversal mutated the host or dismissed Command Center");
        doctor->forceActiveFocus(); settle();
        auto* centerScroll = root->findChild<QQuickItem*>("native-command-center-scroll"); require(centerScroll, "Command Center scroll missing");
        const auto priorScroll = centerScroll->property("contentY");
        const auto priorDoctorY = doctor->y();
        session.tuning = ready; session.tuning["tuningStateCopy"] = "Off for this stream";
        session.tuning["tuningReasonCopy"] = "Automatic adjustment is off for this stream. The saved host preference is not reported here.";
        emit session.hudChanged(); settle();
        focused(*window, doctor, "status refresh stole controller focus");
        require(centerScroll->property("contentY") == priorScroll && qAbs(doctor->y() - priorDoctorY) < 1,
            "status refresh moved the live card or scroll under focus");
        session.audioCopy = "Audio output unavailable."; session.transition("active", true, "Game is connected."); settle();
        requireAudioWarning(root.get(), session.audioCopy);
        session.tuning = ready;
        session.tuning["doctor"] = QVariantMap{{"available", true}, {"title", "Video needs attention"}};
        session.tuning["doctorCanApply"] = true; session.tuning["doctorActionLabel"] = "Review bitrate change";
        session.tuning["healthLabel"] = "Stable"; session.tuning["fresh"] = false;
        emit session.hudChanged(); settle();
        require(doctor->property("text").toString().contains("Video needs attention"), "root Doctor hid the existing fresh diagnosis");
        require(root->findChild<QObject*>("native-stream-overview")->property("text").toString().contains("Health unavailable"), "missing client readings showed healthy stream");
        bitrateAction->forceActiveFocus(); key(*window, Qt::Key_Return);
        auto* received = bitratePopup->findChild<QObject*>("live-bitrate-received");
        session.tuning["fresh"] = true; session.tuning["receivedBitrateKbps"] = QVariant(); emit session.hudChanged(); settle();
        require(received->property("text").toString().contains("Unavailable"), "null receive feedback became measured zero");
        session.tuning["receivedBitrateKbps"] = 0.0; emit session.hudChanged(); settle();
        require(received->property("text").toString().contains("0.0 Mbps"), "fresh measured zero became unavailable");
        session.tuning["fresh"] = false; emit session.hudChanged(); settle();
        require(received->property("text").toString().contains("Unavailable"), "stale receive feedback remained measured");
        QMetaObject::invokeMethod(preview, "leave"); settle();
        focused(*window, bitrateAction, "status refresh lost details return focus");
        // The longest active connection copy and audio outage, at large text.
        session.audioCopy = "Audio is unavailable. Check your SteamOS audio output, then reconnect the stream.";
        session.transition("active", true, "Native stream connected. Continue to send controls to the game.");
        session.showControls(); QMetaObject::invokeMethod(root.get(), "largeText"); settle();
        requireAudioWarning(root.get(), session.audioCopy);
        std::cout << "[OK] NovaHUD Down order and activation boundaries" << std::endl;
        return 0;
    }
    if (app.arguments().contains("--parity-prelaunch-footer")) {
        auto* back = root->findChild<QQuickItem*>("play-setup-back"); require(back, "prelaunch Back missing");
        for (const QSize viewport : {QSize(400,800), QSize(800,1280), QSize(1280,800)}) {
            window->resize(viewport); settle();
            const auto playBounds = primary->mapRectToScene(primary->boundingRect());
            const auto backBounds = back->mapRectToScene(back->boundingRect());
            for (const auto bounds : {playBounds,backBounds})
                require(bounds.left() >= 0 && bounds.right() <= window->width() && bounds.top() >= 0 && bounds.bottom() <= window->height(), "prelaunch footer escaped the actual viewport");
            require(!playBounds.intersects(backBounds), "actual portrait Play and Back targets overlap");
            primary->forceActiveFocus(); settle(); key(*window, Qt::Key_Left);
            focused(*window, back, "prelaunch Left did not reach actual Back");
            key(*window, Qt::Key_Right); focused(*window, primary, "prelaunch Right did not return to actual Play");
        }
        auto* summary = root->findChild<QQuickItem*>("play-setup-plan-summary");
        auto* plan = root->findChild<QQuickItem*>("play-setup-plan");
        require(summary && summary->isVisible() && plan && !plan->isVisible(), "prelaunch did not keep a compact plan with an explicit detail action");
        const auto originalChoice = settings.load("fixture-host", "fixture-game");
        summary->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
        focused(*window, plan, "plan disclosure did not focus its actual reading pane");
        require(plan->isVisible(), "plan disclosure omitted its actual facts");
        require(QMetaObject::invokeMethod(preview, "leave"), "cannot route controller Back from the plan"); settle();
        require(preview->property("opened").toBool() && !plan->isVisible(), "plan Back dismissed Play Setup instead of collapsing its details");
        focused(*window, summary, "plan Back did not restore the disclosure target");
        require(settings.load("fixture-host", "fixture-game") == originalChoice && session.starts == 0, "plan disclosure changed saved choices or launched");
        primary->forceActiveFocus(); settle();
        require(session.starts == 0, "footer traversal launched a session");
        key(*window, Qt::Key_Left); key(*window, Qt::Key_Return);
        require(!preview->property("opened").toBool() && session.starts == 0, "prelaunch Back did not close without launching");
        std::cout << "Actual prelaunch footer geometry and controller Back passed\n"; return 0;
    }
    screenshot("play-setup-defaults.png");
    auto* planSummary = root->findChild<QQuickItem*>("play-setup-plan-summary");
    require(planSummary, "missing production plan disclosure");
    // The legacy Space launcher can have the same game ID in two places.
    // Destination identity and readiness must independently invalidate review.
    auto* setup = root->findChild<QObject*>("play-setup");
    require(setup, "missing production Play Setup");
    preview->setProperty("destinationId", "arcade");
    preview->setProperty("destinationName", "Arcade");
    preview->setProperty("gameId", "706f6c61-7269-4373-8000-6d756c746973");
    settle();
    require(!primary->isEnabled(), "changed destination retained old review");
    QMetaObject::invokeMethod(preview, "close"); settle();
    QMetaObject::invokeMethod(preview, "open"); settle();
    require(primary->isEnabled() && setup->property("planHeadline") == "Play in Arcade"
        && setup->property("planIntro").toString().contains("in Arcade on Living Room PC"), "Space review lost its destination");
    key(*window, Qt::Key_Down); key(*window, Qt::Key_Return);
    preview->setProperty("destinationId", "lounge"); settle();
    require(!primary->isEnabled() && !root->findChild<QObject*>("play-setup-picker")->property("opened").toBool()
        && !settings.load("fixture-host", "706f6c61-7269-4373-8000-6d756c746973").value("custom").toBool(),
        "destination change accepted a copied choice or changed settings");
    focused(*window, root->findChild<QQuickItem*>("play-setup-back"), "destination change lost Back");
    QMetaObject::invokeMethod(preview, "close"); settle();
    preview->setProperty("destinationId", "desktop"); preview->setProperty("destinationName", "Desktop");
    preview->setProperty("gameId", "fixture-game"); preview->setProperty("destinationPlayable", false);
    QMetaObject::invokeMethod(preview, "open"); settle();
    require(!primary->isEnabled() && !preview->property("reviewValid").toBool(), "unready destination offered Play");
    QMetaObject::invokeMethod(preview, "close"); settle();
    preview->setProperty("destinationPlayable", true);
    QMetaObject::invokeMethod(preview, "open"); settle();
    require(primary->isEnabled() && session.starts == 0, "fresh ready review failed or launched automatically");
    key(*window, Qt::Key_Down);
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "Play must reach settings");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    // Physical B calls leave() directly; it must close only the choice menu.
    require(QMetaObject::invokeMethod(preview, "leave"), "cannot route controller Back");
    settle();
    require(preview->property("opened").toBool() && session.starts == 0, "controller Back closed the setup or launched");
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "choice Back lost its row");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Up);
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    screenshot("play-setup-bitrate-choice.png");
    key(*window, Qt::Key_Return);
    screenshot("play-setup-custom.png");
    key(*window, Qt::Key_Down);
    focused(*window, root->findChild<QQuickItem*>("play-setup-face-buttons"), "bitrate must reach face buttons");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    screenshot("play-setup-face-buttons.png");
    key(*window, Qt::Key_Return);
    require(session.starts == 0 && session.stops == 0, "editing settings mutated the host");
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    focused(*window, primary, "settings must return to Play");
    key(*window, Qt::Key_Return);
    require(session.starts == 1 && session.selectedHost == "fixture-host" && session.selectedGame == "fixture-game",
            "review action must launch the selected host/game exactly once");
    require(session.selectedConfiguration == nova::deck::runtime::DeckPlayConfiguration{1920, 1080, 30, 30000, "positions"}.toMap(),
        "Play did not pass the reviewed settings");
    require(primary->property("text") == "Cancel connection", "connecting must expose cancellation");

    session.transition("active", true, "Your game is connected.");
    settle();
    focused(*window, primary, "connected overlay must focus Continue game");
    // Intended input handoff (#485): a run connects with Command Center open and
    // gameplay input held back; Continue, not Close, hands input to the game.
    require(primary->property("text") == "Continue" && session.controlsVisible() && end->isVisible(),
        "connect did not offer Continue to hand input to the game");
    const auto primaryBounds = primary->mapRectToScene(primary->boundingRect());
    const auto disconnectBounds = disconnect->mapRectToScene(disconnect->boundingRect());
    const auto endBounds = end->mapRectToScene(end->boundingRect());
    const bool oneRow = qAbs(primaryBounds.top() - disconnectBounds.top()) < 1
        && qAbs(primaryBounds.top() - endBounds.top()) < 1
        && primaryBounds.right() <= disconnectBounds.left() && disconnectBounds.right() <= endBounds.left();
    const bool fullWidthStack = qAbs(primaryBounds.left() - disconnectBounds.left()) < 1
        && qAbs(primaryBounds.left() - endBounds.left()) < 1
        && qAbs(primaryBounds.width() - disconnectBounds.width()) < 1
        && qAbs(primaryBounds.width() - endBounds.width()) < 1
        && primaryBounds.bottom() <= disconnectBounds.top() && disconnectBounds.bottom() <= endBounds.top();
    require(primaryBounds.isValid() && disconnectBounds.isValid() && endBounds.isValid() && (oneRow || fullWidthStack),
            "Command Center header actions must be one row or a full-width stack");
    screenshot("native-controls-continue.png");
    require(preview->property("players").toList().size() == 3, "waiting controller was omitted from Command Center");
    key(*window, Qt::Key_Right);
    focused(*window, disconnect, "header Right did not reach Disconnect");
    key(*window, Qt::Key_Right);
    focused(*window, end, "header Right did not reach End Session");
    key(*window, Qt::Key_Down);
    focused(*window, root->findChild<QQuickItem*>("native-players-reassign"), "Players/Reassign not reachable");
    key(*window, Qt::Key_Return);
    require(players.reassignments == 1 && !session.controlsVisible() && session.starts == 1 && session.stops == 0,
        "Reassign failed to close controls or restarted/ended the stream");
    key(*window, Qt::Key_Escape);
    focused(*window, primary, "return from Reassign lost Command Center focus");
    key(*window, Qt::Key_Down);
    focused(*window, disconnect, "D-pad down must select Disconnect");
    screenshot("native-controls-disconnect.png");
    key(*window, Qt::Key_Down);
    focused(*window, end, "D-pad down must select End game");
    screenshot("native-controls-end.png");
    key(*window, Qt::Key_Up);
    focused(*window, disconnect, "End game must return through Disconnect");
    key(*window, Qt::Key_Up);
    focused(*window, primary, "D-pad up must return to Continue game");
    key(*window, Qt::Key_Return);
    require(!session.controlsVisible() && !primary->isVisible() && !end->isVisible() && controls->isVisible(),
            "Continue must hide the action buttons");
    require(window->activeFocusItem() != primary && window->activeFocusItem() != end,
            "playing must not keep focus on hidden actions");
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    require(session.stops == 0 && session.starts == 1, "hidden controls must not receive play input");
    key(*window, Qt::Key_Escape);
    focused(*window, primary, "opening controls must recover visible focus");
    require(primary->property("text") == "Close", "reopened Command Center did not offer Close after the handover");
    key(*window, Qt::Key_Escape);
    require(!session.controlsVisible(), "Escape from overlay must resume play");
    const auto point = controls->mapToScene(QPointF(controls->width() / 2, controls->height() / 2));
    QMouseEvent press(QEvent::MouseButtonPress, point, window->mapToGlobal(point),
                      Qt::LeftButton, Qt::LeftButton, Qt::NoModifier);
    QMouseEvent release(QEvent::MouseButtonRelease, point, window->mapToGlobal(point),
                        Qt::LeftButton, Qt::NoButton, Qt::NoModifier);
    QCoreApplication::sendEvent(window, &press);
    QCoreApplication::sendEvent(window, &release);
    settle();
    require(session.controlsVisible(), "pointer Controls action must open the overlay");
    focused(*window, primary, "pointer-opened controls must receive navigation focus");
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    require(session.stops == 0 && confirmation->property("opened").toBool(), "End game bypassed confirmation");
    focused(*window, stay, "end confirmation must initially focus Keep playing");
    screenshot("native-end-confirmation.png");
    require(QMetaObject::invokeMethod(preview, "leave"), "cannot route controller B from confirmation");
    settle();
    require(!confirmation->property("opened").toBool() && session.stops == 0 && session.controlsVisible(),
        "controller B did not dismiss only the end confirmation");
    focused(*window, end, "confirmation Back must return to End game");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Escape);
    require(!confirmation->property("opened").toBool() && session.stops == 0, "Escape ended the game");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Return);
    require(!confirmation->property("opened").toBool() && session.stops == 0, "default confirmation action ended game");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    focused(*window, confirmEnd, "confirmation must reach explicit End game");
    QKeyEvent repeat(QEvent::KeyPress, Qt::Key_Return, Qt::NoModifier, QString(), true, 1);
    QCoreApplication::sendEvent(window, &repeat);
    settle();
    require(session.stops == 0, "held A/Enter confirmed game termination");
    key(*window, Qt::Key_Return);
    require(session.stops == 1, "confirmed End game must stop exactly once");
    focused(*window, primary, "stop must move focus off the disappearing End game action");
    session.transition("stopped", false, "Your game has ended.");
    settle();
    require(primary->property("text") == "Back to Details", "completed stop must expose the return action");
    screenshot("native-controls-stopped.png");
    key(*window, Qt::Key_Return);
    require(!preview->property("opened").toBool(), "return action must close preview");
    focused(*window, library, "closing preview must restore library focus");

    require(QMetaObject::invokeMethod(preview, "open"), "cannot reopen preview");
    settle();
    require(primary->property("text") == "Play", "reopen must clear the prior attempt");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Escape);
    require(session.starts == 2 && session.stops == 2 && preview->property("opened").toBool(),
            "connecting Escape must cancel and stay open until cleanup completes");
    session.transition("failed", false, "The preview could not connect.");
    settle();
    focused(*window, primary, "failure must retain a visible return action");
    key(*window, Qt::Key_Escape);
    focused(*window, library, "failure Escape must return to the library");
    require(QMetaObject::invokeMethod(preview, "open"), "cannot open selection-change review");
    settle();
    preview->setProperty("gameId", "other-game");
    settle();
    require(!primary->isEnabled() && !preview->property("reviewValid").toBool(), "changed selection kept Play enabled");
    focused(*window, root->findChild<QQuickItem*>("play-setup-back"), "stale review lost a way back");
    require(QMetaObject::invokeMethod(primary, "clicked"), "cannot check stale activation guard");
    require(session.starts == 2, "review redirected Play to a different game");
    preview->setProperty("gameId", "fixture-game");
    settle();
    require(!primary->isEnabled(), "stale review silently became live again");
    key(*window, Qt::Key_Escape);
    require(QMetaObject::invokeMethod(preview, "open"), "cannot review selection again");
    settle();
    require(primary->isEnabled() && preview->property("reviewValid").toBool(), "fresh review did not recover");
    key(*window, Qt::Key_Escape);
    require(settings.reset("fixture-host", "fixture-game"), "cannot reset stream-plan fixture");
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", false}});
    require(QMetaObject::invokeMethod(preview, "open"), "cannot review unavailable codec");
    settle();
    require(!primary->isEnabled(), "unsupported codec left Play enabled");
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "unsupported stream lost settings focus");
    require(QMetaObject::invokeMethod(primary, "clicked"), "cannot check unavailable stream guard");
    require(session.starts == 2, "unsupported stream reached session start");
    // #388: Play can become available after the page has opened on a setting. A player who has
    // moved keeps their place; one who has not is taken to Play.
    key(*window, Qt::Key_Down);
    auto* movedTo = root->findChild<QQuickItem*>("play-setup-rate");
    focused(*window, movedTo, "cannot move off the opening setting");
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"maxFps", 30}});
    settle();
    require(primary->isEnabled(), "late plan did not enable Play");
    focused(*window, movedTo, "a late Play took focus from a player who had moved");
    key(*window, Qt::Key_Escape);
    // A press that leaves focus where it was is still the player's: no jump to Play after it.
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", false}});
    require(QMetaObject::invokeMethod(preview, "open"), "cannot review unavailable codec for a press in place");
    settle();
    auto* openedOn = root->findChild<QQuickItem*>("play-setup-resolution");
    focused(*window, openedOn, "press-in-place review lost settings focus");
    key(*window, Qt::Key_X);
    focused(*window, openedOn, "an unhandled key moved focus");
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"maxFps", 30}});
    settle();
    require(primary->isEnabled(), "late plan did not enable Play after a press in place");
    focused(*window, openedOn, "a late Play took focus from a player who had pressed a key");
    key(*window, Qt::Key_Escape);
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", false}});
    require(QMetaObject::invokeMethod(preview, "open"), "cannot review unavailable codec again");
    settle();
    require(!primary->isEnabled(), "unsupported codec left Play enabled on the second review");
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "second unsupported review lost settings focus");
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"maxFps", 30}});
    settle();
    require(primary->isEnabled(), "late plan did not enable Play on the second review");
    focused(*window, primary, "Play became available with the player waiting, and focus stayed on a setting");
    key(*window, Qt::Key_Down);
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "Play no longer reaches settings");
    key(*window, Qt::Key_Up);
    focused(*window, planSummary, "adjusted resolution did not reach the plan disclosure");
    key(*window, Qt::Key_Up);
    focused(*window, primary, "supported adjusted plan did not restore Play navigation");
    key(*window, Qt::Key_Return);
    require(session.starts == 3 && session.selectedConfiguration.value("fps") == 30,
        "Play used saved FPS instead of the displayed effective plan");
    require(settings.load("fixture-host", "fixture-game").value("configuration").toMap().value("fps") == 60,
        "effective stream plan overwrote the saved preference");
    session.transition("stopped", false, "Your game has ended.");
    settle();
    key(*window, Qt::Key_Escape);
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"maxFps", 120}});
    reportedRefresh = 90;
    display.refresh();
    require(QMetaObject::invokeMethod(preview, "open"), "cannot review fast display");
    settle();
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    auto* rate = root->findChild<QQuickItem*>("play-setup-rate");
    focused(*window, rate, "cannot reach rate for fast display");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    screenshot("display-90-rate-choice.png");
    require(window->activeFocusItem() && window->activeFocusItem()->objectName() == "play-setup-choice-2" &&
        window->activeFocusItem()->property("text").toString().startsWith("90 fps"), "90 FPS choice is missing or unfocusable");
    key(*window, Qt::Key_Return);
    require(rate->property("value") == "90 fps", "90 FPS choice was not applied to review");
    key(*window, Qt::Key_Up);
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "rate did not return to resolution");
    key(*window, Qt::Key_Up);
    focused(*window, planSummary, "resolution did not reach the plan disclosure");
    key(*window, Qt::Key_Up);
    focused(*window, primary, "fast-display settings did not return to Play");
    screenshot("display-90-play-setup.png");
    key(*window, Qt::Key_Return);
    require(session.starts == 4 && session.selectedConfiguration.value("fps") == 90, "90 FPS review was not launched");
    session.transition("stopped", false, "Your game has ended.");
    settle();
    key(*window, Qt::Key_Escape);
    require(QMetaObject::invokeMethod(preview, "open"), "cannot reopen saved fast-display review");
    settle();
    reportedRefresh = 60;
    display.refresh();
    window->resize(960, 600);
    settle();
    require(rate->property("value") == "60 fps · Adjusted", "live display change did not update reviewed FPS");
    require(settings.load("fixture-host", "fixture-game").value("configuration").toMap().value("fps") == 90,
        "slower display erased saved 90 FPS preference");
    focused(*window, primary, "display adjustment stole Play focus");
    screenshot("display-60-fallback-960.png");
    reportedRefresh = 90;
    display.refresh();
    settle();
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    reportedRefresh = 60;
    display.refresh();
    settle();
    focused(*window, rate, "withdrawn rate left focus on an obsolete popup choice");
    require(!root->findChild<QObject*>("play-setup-picker")->property("opened").toBool(), "withdrawn rate left the picker open");
    key(*window, Qt::Key_Up);
    focused(*window, root->findChild<QQuickItem*>("play-setup-resolution"), "withdrawn rate did not return to resolution");
    key(*window, Qt::Key_Up);
    focused(*window, planSummary, "withdrawn rate did not reach the plan disclosure");
    key(*window, Qt::Key_Up);
    focused(*window, primary, "withdrawn rate did not return to Play");
    key(*window, Qt::Key_Return);
    require(session.starts == 5 && session.selectedConfiguration.value("fps") == 60, "fallback Play ignored displayed effective rate");
    // Reopen a complete active preview for pointer disconnect and a stale
    // confirmation closed by the host. Neither flow may call End game.
    preview->setProperty("gameId", "fixture-game");
    session.allowDisconnect = true;
    require(QMetaObject::invokeMethod(preview, "close"), "cannot close prior fixture");
    require(QMetaObject::invokeMethod(preview, "open"), "cannot reopen exit fixture");
    settle();
    key(*window, Qt::Key_Return);
    session.transition("active", true, "Your game is connected.");
    settle();
    const int stopsBeforeDisconnect = session.stops;
    const auto tapItem = [&](QQuickItem* item) {
        const auto center = item->mapToScene(QPointF(item->width() / 2, item->height() / 2));
        QMouseEvent down(QEvent::MouseButtonPress, center, window->mapToGlobal(center), Qt::LeftButton, Qt::LeftButton, Qt::NoModifier);
        QMouseEvent up(QEvent::MouseButtonRelease, center, window->mapToGlobal(center), Qt::LeftButton, Qt::NoButton, Qt::NoModifier);
        QCoreApplication::sendEvent(window, &down);
        QCoreApplication::sendEvent(window, &up);
        settle();
    };
    window->resize(960, 600);
    settle();
    tapItem(end);
    focused(*window, stay, "touch End game must open safe confirmation");
    screenshot("native-end-confirmation-960.png");
    session.transition("failed", false, "The host ended this stream.");
    settle();
    require(!confirmation->property("opened").toBool() && !end->isVisible(), "host termination left a stale destructive action");
    require(QMetaObject::invokeMethod(confirmEnd, "clicked"), "cannot probe stale confirmation");
    require(session.stops == stopsBeforeDisconnect, "stale confirmation sent a quit request");
    session.transition("active", true, "Your game is connected.");
    session.showControls();
    settle();
    require(qAbs(primary->height() - disconnect->height()) < 1, "Close height drifted after connection state changes");
    screenshot("native-controls-960.png");
    auto* commandScroll = root->findChild<QQuickItem*>("native-command-center-scroll");
    require(commandScroll, "Command Center scroll missing");
    const qreal scrolledTo = qMin<qreal>(160, commandScroll->property("contentHeight").toReal() - commandScroll->height());
    require(scrolledTo > 0, "Command Center list too short to scroll in the 960x600 fixture");
    commandScroll->setProperty("contentY", scrolledTo);
    settle();
    require(qAbs(commandScroll->property("contentY").toReal() - scrolledTo) < 1, "fixture could not scroll the Command Center list");
    tapItem(disconnect);
    require(session.disconnects == 1 && session.stops == stopsBeforeDisconnect, "touch Disconnect called End game");
    session.transition("disconnected", true, "Finishing disconnect…");
    settle();
    require(!resumeReturn->isVisible() && primary->property("text") != "Resume game", "Resume raced unfinished teardown");
    session.transition("disconnected", false, "Disconnected without ending the game.");
    settle();
    focused(*window, primary, "disconnect completion lost the resume action");
    require(primary->property("text") == "Resume game" && resumeReturn->isVisible(), "completed disconnect has no Resume/Back choice");
    screenshot("native-resume-960.png");
    window->resize(1280, 800);
    settle();
    screenshot("native-resume-1280.png");
    key(*window, Qt::Key_Down);
    focused(*window, resumeReturn, "Resume must retain a D-pad return route");
    key(*window, Qt::Key_Up);
    const int startsBeforeResume = session.starts;
    const auto configurationBeforeResume = session.selectedConfiguration;
    QKeyEvent repeatResume(QEvent::KeyPress, Qt::Key_Return, Qt::NoModifier, QString(), true, 1);
    QCoreApplication::sendEvent(window, &repeatResume);
    settle();
    require(session.resumes == 0, "held activation resumed a session");
    tapItem(primary);
    require(session.resumes == 1 && session.starts == startsBeforeResume && session.selectedConfiguration == configurationBeforeResume,
        "Resume launched a new game or changed the reviewed configuration");
    require(!resumeReturn->isVisible(), "pending Resume left stale return controls");
    session.transition("active", true, "Game resumed.");
    settle();
    require(primary->property("text") == "Continue" && session.controlsVisible(), "resumed stream lost input focus handoff");
    require(commandScroll->property("contentY").toReal() < 1, "Resume kept the previous run's Command Center scroll position");
    session.resumeInput();
    settle();
    // The View+Menu chord and Ctrl+Alt+Shift+M both reach session.showControls().
    session.showControls();
    settle();
    require(primary->property("text") == "Close" && session.controlsVisible(), "chord reopen after the handover did not offer Close");
    tapItem(disconnect);
    session.transition("disconnected", false, "Disconnected without ending the game.");
    settle();
    session.rejectResume = true;
    tapItem(primary);
    require(session.resumes == 1 && !preview->property("resumeError").toString().isEmpty() && resumeReturn->isVisible(),
        "stale resume rejection lost recovery or launched another game");
    session.rejectResume = false;
    session.transition("interrupted", true, "Closing the stream without ending the game…");
    settle();
    require(primary->property("text") != "Reconnect" && !resumeReturn->isVisible(), "Reconnect raced pending teardown");
    const QString interruptedCopy = "The connection was interrupted. Nova did not ask the PC to end the game. Check your connection, then reconnect.";
    session.transition("interrupted", false, interruptedCopy);
    settle();
    focused(*window, primary, "interruption did not focus Reconnect");
    require(primary->property("text") == "Reconnect" && resumeReturn->isVisible() && !end->isVisible() && !disconnect->isVisible(),
        "interruption offered stale game controls");
    screenshot("native-reconnect-1280.png");
    window->resize(960, 600);
    settle();
    screenshot("native-reconnect-960.png");
    key(*window, Qt::Key_Down);
    focused(*window, resumeReturn, "Reconnect trapped D-pad focus");
    key(*window, Qt::Key_Up);
    QCoreApplication::sendEvent(window, &repeatResume);
    settle();
    require(session.reconnects == 0, "held activation started reconnect");
    tapItem(primary);
    require(session.reconnects == 1 && session.starts == startsBeforeResume && session.resumes == 1 &&
        session.selectedConfiguration == configurationBeforeResume && !resumeReturn->isVisible(),
        "Reconnect changed settings, launched a new game, or retained old controls");
    session.transition("interrupted", false, "Couldn't reconnect to the game. Nova did not ask the PC to end it. Check your connection and try again.");
    settle();
    require(primary->property("text") == "Reconnect", "transport failure lost the retry action");
    session.rejectResume = true;
    tapItem(primary);
    require(session.reconnects == 1 && !preview->property("resumeError").toString().isEmpty(), "stale recovery action was accepted");
    session.rejectResume = false;
    key(*window, Qt::Key_Return);
    require(session.reconnects == 2, "controller could not retry reconnect");
    session.transition("active", true, "Game resumed. Continue to send controls to the game.");
    settle();
    require(primary->property("text") == "Continue" && session.controlsVisible(), "reconnected game skipped input handoff");
    session.allowResume = false;
    session.transition("interrupted", false, "The connection was interrupted. Return to the library and check this PC.");
    settle();
    require(primary->property("text") == "Back to Details" && !resumeReturn->isVisible(), "unverified legacy session offered reconnect");
    session.allowResume = true;
    session.transition("interrupted", false, interruptedCopy);
    settle();
    key(*window, Qt::Key_Down);
    key(*window, Qt::Key_Return);
    focused(*window, library, "interruption return did not restore library focus");
    require(session.stops == stopsBeforeDisconnect, "leaving recovery requested End game");
    require(QMetaObject::invokeMethod(preview, "open"), "cannot open automatic recovery fixture");
    settle();
    key(*window, Qt::Key_Return);
    session.automaticAttempt = 2;
    session.transition("reconnecting", true, "Checking whether your game is still available…");
    settle();
    focused(*window, primary, "automatic recovery lost cancel focus");
    require(primary->property("text") == "Cancel reconnect" && !resumeReturn->isVisible() && !end->isVisible(),
        "automatic recovery offered stale actions");
    screenshot("native-auto-reconnect-960.png");
    window->resize(1280, 800);
    settle();
    screenshot("native-auto-reconnect-1280.png");
    QCoreApplication::sendEvent(window, &repeatResume);
    settle();
    require(session.stops == stopsBeforeDisconnect, "held activation cancelled automatic recovery");
    tapItem(primary);
    require(session.stops == stopsBeforeDisconnect + 1, "touch could not cancel automatic recovery");
    session.transition("interrupted", false, "Automatic reconnect cancelled. The game was not asked to quit.");
    settle();
    require(primary->property("text") == "Reconnect" && resumeReturn->isVisible(), "cancelled recovery lost manual fallback");
    session.transition("connecting", true, "Connecting video and audio…");
    settle();
    key(*window, Qt::Key_Escape);
    require(session.stops == stopsBeforeDisconnect + 2, "Escape could not cancel an in-flight automatic reconnect");
    session.automaticAttempt = 0;
    session.transition("interrupted", false, "Automatic reconnect stopped after four attempts. Check your connection, then reconnect when you're ready.");
    settle();
    require(primary->property("text") == "Reconnect", "exhausted budget lost manual recovery");
    key(*window, Qt::Key_Escape);
    focused(*window, library, "automatic recovery return lost library focus");
    require(QMetaObject::invokeMethod(preview, "open"), "cannot open sleep fixture");
    settle();
    key(*window, Qt::Key_Return);
    session.transition("active", true, "Your game is connected.");
    session.showControls();
    settle();
    tapItem(end);
    require(confirmation->property("opened").toBool(), "sleep fixture lost end confirmation");
    session.sleeping = true;
    session.transition("disconnected", false, "Stream paused for sleep. Resume when you're ready.");
    settle();
    require(!confirmation->property("opened").toBool() && primary->property("text") == "Waiting for wake" &&
        !primary->isEnabled() && !resumeReturn->isVisible() && !end->isVisible() && !disconnect->isVisible(),
        "sleep retained live, resume, or destructive controls");
    screenshot("native-sleep-1280.png");
    window->resize(960, 600);
    settle();
    screenshot("native-sleep-960.png");
    const int startsBeforeSleep = session.starts, resumesBeforeSleep = session.resumes;
    require(QMetaObject::invokeMethod(primary, "clicked"), "cannot probe stale sleeping action");
    key(*window, Qt::Key_Return);
    QCoreApplication::sendEvent(window, &repeatResume);
    require(session.starts == startsBeforeSleep && session.resumes == resumesBeforeSleep, "sleep accepted stale activation");
    session.sleeping = false;
    session.transition("disconnected", false, "Stream paused for sleep. Resume when you're ready.");
    settle();
    focused(*window, primary, "wake did not focus Resume game");
    require(primary->property("text") == "Resume game" && primary->isEnabled() && resumeReturn->isVisible(),
        "wake lost manual resume and return choices");
    screenshot("native-wake-960.png");
    window->resize(1280, 800);
    settle();
    screenshot("native-wake-1280.png");
    key(*window, Qt::Key_Down);
    focused(*window, resumeReturn, "wake lost D-pad return route");
    key(*window, Qt::Key_Up);
    QCoreApplication::sendEvent(window, &repeatResume);
    settle();
    require(session.resumes == resumesBeforeSleep, "wake replayed held activation");
    tapItem(primary);
    require(session.resumes == resumesBeforeSleep + 1 && session.starts == startsBeforeSleep,
        "wake tap launched a new game instead of resuming");
    session.transition("active", true, "Game resumed. Continue to send controls to the game.");
    settle();
    require(primary->property("text") == "Continue" && session.controlsVisible(), "wake skipped input handoff");
    session.transition("disconnected", false, "Disconnected without ending the game.");
    settle();
    key(*window, Qt::Key_Escape);
    require(QMetaObject::invokeMethod(preview, "open"), "cannot open audio recovery fixture");
    settle();
    key(*window, Qt::Key_Return);
    session.transition("active", true, "Your game is connected.");
    session.resumeInput();
    settle();
    auto* audioNotice = root->findChild<QQuickItem*>("native-audio-notice");
    require(audioNotice && !audioNotice->isVisible(), "healthy audio showed a recovery notice");
    auto* gameFocus = window->activeFocusItem();
    session.audioCopy = "Reconnecting audio. Video and controls can continue.";
    session.transition("active", true, "Your game is connected.");
    settle();
    require(audioNotice->isVisible() && !session.controlsVisible() && window->activeFocusItem() == gameFocus,
        "audio recovery stole gameplay focus or remained hidden");
    screenshot("native-audio-recovery-1280.png");
    window->resize(960, 600);
    settle();
    screenshot("native-audio-recovery-960.png");
    session.audioCopy = "Audio is waiting for an output. Check your SteamOS audio output.";
    session.transition("active", true, "Native stream connected. Continue to send controls to the game.");
    session.showControls();
    settle();
    focused(*window, primary, "audio outage lost Continue game focus");
    require(primary->property("text") == "Close" && !audioNotice->isVisible(), "audio outage changed stream controls");
    requireAudioWarning(root.get(), session.audioCopy);
    screenshot("native-audio-waiting-960.png");
    session.audioCopy.clear();
    session.transition("active", true, "Your game is connected.");
    session.resumeInput();
    settle();
    require(!audioNotice->isVisible() && !session.controlsVisible(), "recovered audio left a stale notice or opened controls");
    session.transition("disconnected", false, "Disconnected without ending the game.");
    settle();
    key(*window, Qt::Key_Escape);
    require(QMetaObject::invokeMethod(preview, "open"), "cannot reopen Space fixture");
    settle();
    key(*window, Qt::Key_Return);
    session.allowDisconnect = false;
    session.transition("active", true, "Your Space is connected.");
    settle();
    require(!disconnect->isVisible(), "Space exposed ordinary keep-running disconnect");
    key(*window, Qt::Key_Down);
    focused(*window, end, "hidden Disconnect trapped D-pad focus");
    auto* scaleAction=root->findChild<QQuickItem*>("native-video-scale");
    auto* scalePopup=root->findChild<QObject*>("video-scale-popup");
    auto* scaleBack=scalePopup->findChild<QQuickItem*>("video-scale-back");
    auto* legacySurface=root->findChild<QQuickItem*>("nova-native-stream-surface");
    require(scaleAction && scalePopup && scaleBack && legacySurface,"scaling controls missing");
    const auto profileBeforeScaling=settings.load(preview->property("hostId").toString(),preview->property("gameId").toString());
    const int startsBeforeScaling=session.starts;
    auto* appearanceAction=root->findChild<QQuickItem*>("native-appearance");
    appearanceAction->forceActiveFocus(); key(*window,Qt::Key_Down); focused(*window,scaleAction,"scaling row unreachable");
    key(*window,Qt::Key_Return);
    auto* scaleFit=visualChild(window->contentItem(),"video-scale-fit");
    auto* scaleFill=visualChild(window->contentItem(),"video-scale-fill");
    auto* scaleStretch=visualChild(window->contentItem(),"video-scale-stretch");
    require(scaleFit && scaleFill && scaleStretch,"scaling choices missing");
    focused(*window,scaleFit,"saved scaling did not receive focus");
    key(*window,Qt::Key_Down); require(QMetaObject::invokeMethod(preview,"leave"),"scaling Back route missing"); settle();
    require(settings.videoScaleMode()=="fit" && session.controlsVisible(),"navigation saved scaling or resumed input");
    focused(*window,scaleAction,"scaling Back lost row focus");
    key(*window,Qt::Key_Return); key(*window,Qt::Key_Down); key(*window,Qt::Key_Return);
    require(settings.videoScaleMode()=="fill" && legacySurface->property("videoScaleMode")=="fill","scaling did not reach legacy presenter");
    focused(*window,scaleFill,"save moved scaling focus");
    screenshot("native-video-scaling-1280.png");
    window->resize(960,600); settle(); screenshot("native-video-scaling-960.png");
    key(*window,Qt::Key_Down); key(*window,Qt::Key_Return);
    require(settings.videoScaleMode()=="stretch" && legacySurface->property("videoScaleMode")=="stretch","Stretch did not update live preference");
    require(scaleBack->mapToScene(QPointF(0,scaleBack->height())).y()<=window->height(),"scaling footer clipped");
    session.resumeInput(); settle(); require(!scalePopup->property("opened").toBool(),"resume retained scaling editor");
    session.showControls(); settle(); scaleAction->forceActiveFocus(); key(*window,Qt::Key_Return);
    focused(*window,scaleStretch,"reopen lost saved scaling selection");
    QMetaObject::invokeMethod(preview,"leave"); settle();
    require(session.starts==startsBeforeScaling && settings.load(preview->property("hostId").toString(),preview->property("gameId").toString())==profileBeforeScaling,
        "scaling relaunched or changed the stream profile");
    require(settings.resetVideoScaleMode(),"scaling reset failed"); window->resize(1280,800); settle();
    auto* hudAction = root->findChild<QQuickItem*>("native-hud-settings");
    auto* mouseAction = root->findChild<QQuickItem*>("native-mouse-mode");
    require(mouseAction && mouseAction->isEnabled(), "mouse mode action missing");
    scaleAction->forceActiveFocus(); key(*window,Qt::Key_Down); focused(*window,mouseAction,"mouse mode unreachable");
    key(*window,Qt::Key_Return); require(settings.mouseMode()=="relative", "Command Center did not choose relative aiming");
    root->setProperty("relativeAvailable",false); settle();
    require(mouseAction->isEnabled(), "unavailable capture prevented returning to direct mode");
    key(*window,Qt::Key_Return); require(settings.mouseMode()=="direct" && !mouseAction->isEnabled(), "unavailable relative capture was selectable");
    scaleAction->forceActiveFocus(); key(*window,Qt::Key_Down); focused(*window,hudAction,"disabled mouse action trapped focus");
    root->setProperty("relativeAvailable",true); settle();
    auto* hudPopup = root->findChild<QObject*>("hud-settings-popup");
    auto* hud = root->findChild<QQuickItem*>("nova-stream-hud");
    require(hudAction && hudPopup && hud && !hud->isVisible(), "HUD integration missing or not off by default");
    hudAction->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
    focused(*window, root->findChild<QQuickItem*>("hud-toggle"), "HUD picker did not receive focus");
    key(*window, Qt::Key_Return);
    require(QMetaObject::invokeMethod(preview, "leave"), "cannot route Back from HUD settings");
    settle();
    require(!hudPopup->property("opened").toBool() && session.controlsVisible(), "HUD Back resumed or closed the game");
    focused(*window, hudAction, "HUD Back lost its Command Center row");
    session.resumeInput(); settle();
    require(hud->isVisible() && root->findChild<QQuickItem*>("hud-fps")->property("text") == "59.8", "active game did not show live HUD");
    // The display-mode chip reads the capabilities bound to the presenting window, and only
    // beside fresh stream readings.
    reportedRefresh = 90; display.refresh();
    session.tuning["fresh"] = true; emit session.hudChanged(); settle();
    require(hud->property("displayModeHz").toInt() == 90, "the presenting window's display mode did not reach the HUD");
    session.tuning.remove("fresh"); emit session.hudChanged(); settle();
    require(hud->property("displayModeHz").toInt() == 0, "a display mode outlived fresh stream readings");
    reportedRefresh = 60; display.refresh(); settle();
    screenshot("native-hud-minimal-1280.png");
    QMetaObject::invokeMethod(hud, "commandCenterRequested"); settle();
    require(session.controlsVisible() && !hud->isVisible(), "HUD hold failed to open Command Center safely");
    focused(*window, primary, "HUD-opened Command Center lost initial focus");
    session.transition("disconnected", false, "Disconnected."); settle();
    require(!hud->isVisible(), "terminal stream kept HUD visible");

    session.transition("active", true, "Game is active."); session.showControls(); settle();
    auto* tuning = root->findChild<QQuickItem*>("native-live-tuning");
    auto* sharedDetails = root->findChild<QObject*>("live-bitrate-popup");
    auto* hostToggle = sharedDetails->findChild<QQuickItem*>("stream-details-host-tuning");
    auto* hostConfirm = sharedDetails->findChild<QQuickItem*>("stream-details-tuning-confirm");
    auto* hostConfirmation = sharedDetails->findChild<QObject*>("stream-details-tuning-confirmation");
    require(tuning && tuning->isEnabled(), "unavailable tuning details must remain readable");
    session.tuning = {{"hostFresh", true}, {"tuningReviewVersion", "review-a"}, {"canTune", true},
        {"tuningKnown", true}, {"tuningEnabled", false}, {"tuningBusy", false}};
    emit session.hudChanged(); settle();
    tuning->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(sharedDetails->property("opened").toBool() && session.tuningWrites == 0, "opening tuning details changed host setting");
    hostToggle->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(hostConfirmation->property("opened").toBool() && session.tuningWrites == 0, "host control skipped confirmation");
    session.tuning["hostFresh"] = false; emit session.hudChanged(); settle();
    hostConfirm->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(session.tuningWrites == 0, "stale confirmation wrote host setting");
    QMetaObject::invokeMethod(preview, "leave"); settle();
    session.tuning["hostFresh"] = true; emit session.hudChanged(); settle();
    hostToggle->forceActiveFocus(); key(*window, Qt::Key_Return);
    hostConfirm->forceActiveFocus(); key(*window, Qt::Key_Return); key(*window, Qt::Key_Return);
    require(session.tuningWrites == 1 && session.tuningRequested && session.controlsVisible(), "confirmed tuning On did not send exactly one request");
    require(!session.tuning.value("tuningEnabled").toBool(), "pending tuning changed confirmed preference");
    session.tuning["tuningBusy"] = false; session.tuning["canTune"] = true;
    session.tuning["tuningEnabled"] = true; session.tuning["tuningReviewVersion"] = "review-b";
    emit session.hudChanged(); settle();
    QMetaObject::invokeMethod(preview, "leave"); settle();
    QMetaObject::invokeMethod(root.get(), "largeText"); window->resize(960, 600); settle();
    // Touch opens the same details without writing; only the confirmation writes.
    tuning->forceActiveFocus(); settle();
    const auto tuningPoint = tuning->mapToScene(QPointF(tuning->width() / 2, tuning->height() / 2));
    QMouseEvent down(QEvent::MouseButtonPress, tuningPoint, window->mapToGlobal(tuningPoint), Qt::LeftButton, Qt::LeftButton, Qt::NoModifier);
    QMouseEvent up(QEvent::MouseButtonRelease, tuningPoint, window->mapToGlobal(tuningPoint), Qt::LeftButton, Qt::NoButton, Qt::NoModifier);
    QCoreApplication::sendEvent(window, &down); QCoreApplication::sendEvent(window, &up); settle();
    require(sharedDetails->property("opened").toBool() && session.tuningWrites == 1, "touch details opening mutated host");
    hostToggle->forceActiveFocus(); key(*window, Qt::Key_Return);
    hostConfirm->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(session.tuningWrites == 2 && !session.tuningRequested, "confirmed tuning Off did not use guarded route");
    session.tuning["tuningBusy"] = false; session.tuning["canTune"] = false;
    emit session.hudChanged(); settle(); hostToggle->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(!hostConfirmation->property("opened").toBool() && session.tuningWrites == 2, "permission loss retained host toggle authority");
    QMetaObject::invokeMethod(preview, "leave"); settle();
    focused(*window, tuning, "read-only details Back lost original row");


    session.tuning = {{"hostFresh", true}, {"canTune", true}, {"tuningKnown", true}, {"tuningEnabled", true}, {"tuningBusy", false},
        {"canSetBitrate", true}, {"appliedBitrateKbps", 20000}, {"requestedBitrateKbps", 20000}, {"codec", "PyroWave"},
        {"bitrateUnitsMode","request"},{"maximumBitrateKbps",500000},{"suggestedBitrateKbps",201125},{"fresh",true},{"receivedBitrateKbps",18750},
        {"bitrateCopy", "Choose a fixed bitrate. Applying it turns Live Tuning off."}};
    emit session.hudChanged(); settle();
    auto* bitrateAction = root->findChild<QQuickItem*>("native-live-bitrate");
    auto* bitratePopup = root->findChild<QObject*>("live-bitrate-popup");
    auto* bitratePlus = bitratePopup->findChild<QQuickItem*>("live-bitrate-plus");
    auto* bitrateMinus = bitratePopup->findChild<QQuickItem*>("live-bitrate-minus");
    auto* bitrateApply = bitratePopup->findChild<QQuickItem*>("live-bitrate-apply");
    auto* bitrateDone = bitratePopup->findChild<QQuickItem*>("live-bitrate-done");
    require(bitrateAction && bitratePopup && bitrateApply && bitratePlus && bitrateMinus, "live bitrate controls missing");
    tuning->forceActiveFocus(); settle(); key(*window, Qt::Key_Up);
    focused(*window, bitrateAction, "fixed bitrate row not reachable from tuning switch");
    const auto readyBitrate = session.tuning;
    auto* useSuggested=bitratePopup->findChild<QQuickItem*>("live-bitrate-suggested");
    require(useSuggested,"suggested controller action missing");
    session.tuning = {{"canSetBitrate", false}, {"hostRefreshing", true}, {"bitrateCopy", "Refreshing host state…"}};
    emit session.hudChanged(); settle(); key(*window, Qt::Key_Return);
    require(bitratePopup->property("opened").toBool() && session.bitrateWrites == 0, "refresh prevented read-only bitrate details");
    QMetaObject::invokeMethod(preview, "leave"); settle();
    focused(*window, bitrateAction, "refresh details Back lost origin");
    session.tuning = readyBitrate; emit session.hudChanged(); settle();
    key(*window, Qt::Key_Return); focused(*window, bitrateMinus, "picker did not focus the decrement control");
    // A transient host refresh keeps the focused draft control and its D-pad route;
    // it can neither edit the draft nor write until fresh owner feedback returns.
    const QVariantMap refreshing{{"canSetBitrate", false}, {"hostRefreshing", true}, {"bitrateCopy", "Refreshing host state…"}};
    const auto draftBeforeRefresh = bitratePopup->property("draftKbps");
    session.tuning = refreshing; emit session.hudChanged(); settle();
    focused(*window, bitrateMinus, "host refresh dropped the focused decrement control");
    key(*window, Qt::Key_Left); key(*window, Qt::Key_Right);
    focused(*window, bitrateMinus, "host refresh moved focus to an unavailable sibling");
    require(bitratePopup->property("draftKbps") == draftBeforeRefresh && session.bitrateWrites == 0, "refresh-time draft control edited or wrote");
    session.tuning = readyBitrate; emit session.hudChanged(); settle();
    focused(*window, bitrateMinus, "decrement focus did not survive fresh-refresh-fresh");
    session.tuning = refreshing; emit session.hudChanged(); settle();
    QMetaObject::invokeMethod(preview, "leave"); settle();
    require(!bitratePopup->property("opened").toBool() && session.bitrateWrites == 0, "Back during refresh kept the picker or wrote");
    focused(*window, bitrateAction, "Back from a refreshing draft control lost its origin row");
    session.tuning = readyBitrate; emit session.hudChanged(); settle();
    key(*window, Qt::Key_Return); focused(*window, bitrateMinus, "reopened picker did not focus the decrement control");
    require(bitratePopup->findChild<QQuickItem*>("live-bitrate-pyrowave-guidance")->isVisible(), "PyroWave bitrate guidance missing");
    key(*window,Qt::Key_Up);focused(*window,useSuggested,"suggestion unreachable by controller");key(*window,Qt::Key_Return);
    require(bitratePopup->property("draftKbps")==201125 && session.bitrateWrites==0,"suggestion rounded advice or mutated host");
    require(bitratePopup->findChild<QObject*>("live-bitrate-received")->property("text").toString().contains("18.8 Mbps"),"received payload line missing");
    session.tuning = refreshing; emit session.hudChanged(); settle();
    focused(*window, useSuggested, "host refresh dropped the focused suggestion");
    require(useSuggested->isVisible(), "focused suggestion vanished during refresh");
    bitratePopup->setProperty("draftKbps", 20000); key(*window, Qt::Key_Return);
    require(bitratePopup->property("draftKbps") == 20000 && session.bitrateWrites == 0, "refresh-time suggestion edited the draft or wrote");
    session.tuning = readyBitrate; emit session.hudChanged(); settle();
    focused(*window, useSuggested, "suggestion focus did not survive fresh-refresh-fresh");
    bitratePopup->setProperty("draftKbps",20000);key(*window,Qt::Key_Down);
    key(*window, Qt::Key_Right); key(*window, Qt::Key_Return);
    require(bitratePopup->property("draftKbps") == 30000 && session.bitrateWrites == 0, "draft adjustment mutated host");
    key(*window, Qt::Key_Down); focused(*window, bitrateApply, "Apply not reachable from increment");
    window->resize(1280, 800); settle(); screenshot("live-bitrate-review-1280.png");
    window->resize(960, 600); settle(); screenshot("live-bitrate-review-large-960.png");
    key(*window, Qt::Key_Return); key(*window, Qt::Key_Return);
    require(session.bitrateWrites == 1 && session.requestedBitrate == 30000 && session.tuning.value("appliedBitrateKbps") == 20000,
        "Apply duplicated a mutation or optimistically painted requested bitrate");
    focused(*window, bitrateApply, "pending fixed bitrate lost controller focus");
    screenshot("live-bitrate-pending-960.png");
    require(bitrateApply->mapToScene(QPointF(0, bitrateApply->height())).y() <= window->height(), "pending bitrate feedback clipped below screen");
    session.tuning["tuningBusy"] = false; session.tuning["bitrateBusy"] = false; session.tuning["canSetBitrate"] = true;
    session.tuning["appliedBitrateKbps"] = 21000; session.tuning["tuningEnabled"] = false;
    session.tuning["bitrateCopy"] = "Applied 21 Mbps. Live Tuning is off.";
    emit session.hudChanged(); settle();
    require(QMetaObject::invokeMethod(preview, "leave"), "Back did not reach bitrate picker"); settle();
    require(!bitratePopup->property("opened").toBool() && session.controlsVisible(), "picker Back resumed game or kept modal open");
    focused(*window, bitrateAction, "picker Back lost Command Center row");
    key(*window, Qt::Key_Return);
    bitratePopup->setProperty("draftKbps", 300000); bitratePlus->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
    require(bitratePopup->property("draftKbps") == 310000, "explicit host range was not used");
    session.tuning["appliedBitrateKbps"] = 200000; session.tuning["requestedBitrateKbps"] = 200000;
    session.tuning["bitrateRequestKbps"] = 300000;
    session.tuning["selectedRequestBudgetKbps"] = 250000;
    session.tuning["effectiveRequestBudgetKbps"] = 240000;
    session.tuning["requestedVideoKbps"] = 200000;
    session.tuning["bitrateCopy"] = "Your 300 Mbps request wasn't confirmed. The PC reports a 200 Mbps target. Check the PC's bitrate limits and current settings.";
    emit session.hudChanged(); settle(); key(*window, Qt::Key_Down);
    focused(*window, bitrateApply, "high-rate picker lost Apply focus");
    const auto rateLabels = bitratePopup->findChild<QObject*>("live-bitrate-applied")->property("text").toString();
    require(rateLabels.contains("Your pending / last request: 300 Mbps") && rateLabels.contains("Selected request budget (host): 250 Mbps") &&
        rateLabels.contains("Effective request budget: 240 Mbps") && rateLabels.contains("Requested video target: 200 Mbps") &&
        rateLabels.contains("Encoder applied video target: 200 Mbps"), "local request was conflated with the PC target or encoder acknowledgement");
    screenshot("live-bitrate-high-rate-large-960.png");
    require(bitrateApply->mapToScene(QPointF(0, bitrateApply->height())).y() <= window->height(), "high-rate feedback clipped with large text");
    bitratePopup->setProperty("draftKbps", 1000); bitrateMinus->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
    require(bitratePopup->property("draftKbps") == 1000 && session.bitrateWrites == 1, "picker exceeded lower bound or wrote while editing");
    // A touch adjustment edits the draft without submitting it.
    bitratePopup->setProperty("draftKbps", 21000); bitratePlus->forceActiveFocus(); settle();
    const auto plusPoint = bitratePlus->mapToScene(QPointF(bitratePlus->width()/2, bitratePlus->height()/2));
    QMouseEvent plusDown(QEvent::MouseButtonPress, plusPoint, window->mapToGlobal(plusPoint), Qt::LeftButton, Qt::LeftButton, Qt::NoModifier);
    QMouseEvent plusUp(QEvent::MouseButtonRelease, plusPoint, window->mapToGlobal(plusPoint), Qt::LeftButton, Qt::NoButton, Qt::NoModifier);
    QCoreApplication::sendEvent(window, &plusDown); QCoreApplication::sendEvent(window, &plusUp); settle();
    require(bitratePopup->property("draftKbps") == 31000 && session.bitrateWrites == 1, "touch adjustment sent a mutation or failed");
    session.tuning["canSetBitrate"] = false; session.tuning["bitrateCopy"] = "This session doesn't allow host tuning.";
    emit session.hudChanged(); bitrateApply->forceActiveFocus(); settle(); key(*window, Qt::Key_Return);
    require(session.bitrateWrites == 1 && bitrateApply->property("text") == "Unavailable", "permission withdrawal allowed fixed-rate save");
    key(*window, Qt::Key_Down); focused(*window, bitrateDone, "denied picker trapped controller focus");
    session.resumeInput(); settle(); require(!bitratePopup->property("opened").toBool(), "resuming gameplay left bitrate picker open");
    session.showControls(); session.tuning["canSetBitrate"] = true; emit session.hudChanged(); settle();
    bitrateAction->forceActiveFocus(); key(*window, Qt::Key_Return);
    session.transition("disconnected", false, "Disconnected."); settle();
    require(!bitratePopup->property("opened").toBool() && session.bitrateWrites == 1, "teardown retained picker or submitted draft");

    // Doctor shares the production parser/projection and modal. The first
    // fixture is observational and must never dispatch a mutation.
    QFile doctorFixture(QStringLiteral(NOVA_DECK_DOCTOR_FIXTURE));
    require(doctorFixture.open(QIODevice::ReadOnly), "Doctor fixture missing");
    const auto finding = nova::deck::polaris::doctorPresentation(QJsonDocument::fromJson(doctorFixture.readAll()).object());
    session.transition("active", true, "Game is active."); session.showControls();
    // With write permission withdrawn, both read-only details rows stay in the
    // D-pad route. Navigating either direction must not submit a host change.
    session.tuning = {{"canTune", false}, {"bitrateBusy", true}};
    emit session.hudChanged(); settle();
    require(tuning->isEnabled() && bitrateAction->isEnabled(), "read-only stream details became unreachable");
    const int writesBeforeReadOnlyNavigation = session.tuningWrites + session.bitrateWrites;
    hudAction->forceActiveFocus(); settle(); key(*window, Qt::Key_Down);
    focused(*window, bitrateAction, "NovaHUD Down skipped the enabled Live Bitrate row");
    key(*window, Qt::Key_Down);
    focused(*window, tuning, "Live Bitrate Down skipped read-only Live Tuning details");
    key(*window, Qt::Key_Down);
    focused(*window, root->findChild<QQuickItem*>("native-doctor"), "Live Tuning Down did not reach Doctor");
    key(*window, Qt::Key_Up); focused(*window, tuning, "Doctor Up skipped read-only Live Tuning details");
    key(*window, Qt::Key_Up); focused(*window, bitrateAction, "Live Tuning Up did not return to Live Bitrate");
    require(session.tuningWrites + session.bitrateWrites == writesBeforeReadOnlyNavigation, "read-only details navigation submitted a host change");
    session.tuning = {{"hostFresh", true}, {"doctor", finding}, {"canRefreshDiagnostics", true},
        {"appliedBitrate", "20.0M"}, {"qualityLimit", "40.0M"}, {"host", "4.2ms"}, {"bitrate", "19.6M"},
        {"jitter", "2ms"}, {"incoming", "60.0"}, {"decoded", "59.9"}, {"resolution", "1280×800"}, {"codec", "H.264"}};
    emit session.hudChanged(); settle();
    auto* doctorAction = root->findChild<QQuickItem*>("native-doctor");
    auto* doctorPopup = root->findChild<QObject*>("doctor-popup");
    require(doctorAction && doctorPopup, "Doctor entry missing");
    hudAction->forceActiveFocus(); key(*window, Qt::Key_Down);
    focused(*window, bitrateAction, "read-only Bitrate details left the Doctor navigation route");
    key(*window, Qt::Key_Down); focused(*window, tuning, "read-only Live Tuning details left the Doctor navigation route");
    key(*window, Qt::Key_Down);
    focused(*window, doctorAction, "Doctor unreachable when host tuning is unavailable");
    key(*window, Qt::Key_Return);
    // Repeater delegates belong to the visual tree, not the QObject owner tree.
    auto* diagnosisTab = visualChild(window->contentItem(), "doctor-tab-0");
    auto* evidenceTab = visualChild(window->contentItem(), "doctor-tab-1");
    auto* sessionTab = visualChild(window->contentItem(), "doctor-tab-2");
    auto* reader = root->findChild<QQuickItem*>("doctor-reading-pane");
    auto* scroll = root->findChild<QQuickItem*>("doctor-scroll");
    auto* refresh = root->findChild<QQuickItem*>("doctor-refresh");
    auto* doctorBack = root->findChild<QQuickItem*>("doctor-back");
    require(doctorAction && doctorPopup && diagnosisTab && evidenceTab && sessionTab && reader && scroll && refresh && doctorBack,
        "Doctor controls missing after opening");
    focused(*window, diagnosisTab, "Doctor did not focus Diagnosis");
    require(doctorPopup->property("opened").toBool() && root->findChild<QObject*>("doctor-title")->property("text").toString() == "Streaming telemetry looks ready.",
        "Doctor discarded the host-provided wording");
    window->resize(1280, 800); settle(); screenshot("doctor-diagnosis-1280.png");
    window->resize(960, 600); settle(); screenshot("doctor-diagnosis-large-960.png");
    require(doctorBack->mapToScene(QPointF(0, doctorBack->height())).y() <= window->height(), "Doctor footer clipped with large text");
    key(*window, Qt::Key_Right); key(*window, Qt::Key_Return);
    require(doctorPopup->property("page") == 1, "Evidence tab did not open");
    key(*window, Qt::Key_Down); focused(*window, reader, "Doctor evidence cannot receive D-pad scrolling");
    key(*window, Qt::Key_Down);
    require(scroll->property("contentY").toReal() > 0, "D-pad did not scroll evidence");
    const auto beforeUpdate = scroll->property("contentY").toReal(); emit session.hudChanged(); settle();
    focused(*window, reader, "live Doctor update lost reading focus");
    require(scroll->property("contentY").toReal() == beforeUpdate, "unchanged readings reset scroll");
    screenshot("doctor-evidence-large-960.png");
    for (int i = 0; i < 50 && window->activeFocusItem() == reader; ++i) key(*window, Qt::Key_Down);
    focused(*window, refresh, "D-pad was trapped at the end of evidence");
    const int writesBefore = session.tuningWrites + session.bitrateWrites;
    key(*window, Qt::Key_Return); key(*window, Qt::Key_Return);
    require(session.diagnosticsRefreshes == 1 && refresh->property("text") == "Refreshing…", "Doctor refresh not coalesced");
    focused(*window, refresh, "Doctor refresh lost focus");
    require(!doctorPopup->property("available").toBool(), "refresh retained stale Doctor findings");
    session.tuning["hostFresh"] = true; session.tuning["doctor"] = finding;
    session.tuning["diagnosticsRefreshing"] = false; session.tuning["canRefreshDiagnostics"] = true;
    emit session.hudChanged(); settle();
    focused(*window, refresh, "fresh Doctor result moved focus");
    sessionTab->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(doctorPopup->property("page") == 2 && root->findChild<QObject*>("doctor-host-readings")->property("text").toString().contains("20.0Mbps"),
        "Session page lost separate applied bitrate");
    screenshot("doctor-session-large-960.png");
    auto* limits = root->findChild<QObject*>("doctor-client-measurement-limits");
    require(limits && limits->property("text").toString().contains("unavailable until fresh video sequence"), "absent loss presented as measured");
    // Nova's Doctor remarks on a round trip under 2 ms, and only then (#424).
    auto* remark = root->findChild<QQuickItem*>("doctor-faster-than-light");
    require(remark, "Doctor's remark missing");
    const auto remarked = [&](const char* rtt) { session.tuning["rtt"] = rtt; emit session.hudChanged(); settle(); return remark->isVisible(); };
    require(remarked("1ms"), "a 1 ms round trip earned no remark");
    require(remarked("1.5ms"), "a 1.5 ms round trip earned no remark");
    require(!remarked("2ms"), "2 ms is not under 2 ms");
    require(!remarked("40ms"), "a slow round trip was remarked on");
    require(!remarked("--"), "no reading was remarked on");
    session.tuning.remove("rtt"); emit session.hudChanged(); settle();
    session.tuning["fresh"] = true; session.tuning["mediaLossFresh"] = true;
    session.tuning["mediaLossSource"] = "Video frame sequence"; session.tuning["mediaLoss"] = "2.5%";
    emit session.hudChanged(); settle();
    require(limits->property("text").toString().contains("2.5% from video frame sequence gaps"), "Doctor lost measured loss provenance");
    screenshot("doctor-client-loss-large-960.png");
    session.tuning["mediaLossSource"] = "Control channel"; emit session.hudChanged(); settle();
    require(limits->property("text").toString().contains("unavailable until fresh video sequence"), "control loss entered client media reading");
    session.tuning["mediaLossSource"] = "Video frame sequence"; session.tuning["fresh"] = false; emit session.hudChanged(); settle();
    require(limits->property("text").toString().contains("unavailable until fresh video sequence"), "stale loss remained visible");
    // Touch uses the same tab/refresh routes.
    const auto tap = [&](QQuickItem* item) {
        const auto point = item->mapToScene(QPointF(item->width()/2, item->height()/2));
        QMouseEvent down(QEvent::MouseButtonPress, point, window->mapToGlobal(point), Qt::LeftButton, Qt::LeftButton, Qt::NoModifier);
        QMouseEvent up(QEvent::MouseButtonRelease, point, window->mapToGlobal(point), Qt::LeftButton, Qt::NoButton, Qt::NoModifier);
        QCoreApplication::sendEvent(window, &down); QCoreApplication::sendEvent(window, &up); settle();
    };
    auto* reportTab = visualChild(window->contentItem(), "doctor-tab-3");
    require(reportTab, "Report tab missing");
    sessionTab->forceActiveFocus(); key(*window, Qt::Key_Right); focused(*window, reportTab, "D-pad cannot reach Report");
    key(*window, Qt::Key_Return); require(doctorPopup->property("page") == 3, "Report tab did not open");
    key(*window, Qt::Key_Down); focused(*window, reader, "Report reader unreachable");
    for (int i=0;i<30 && !refresh->hasActiveFocus();++i) key(*window, Qt::Key_Down);
    focused(*window, refresh, "D-pad cannot reach Save report");
    session.reportDirectory = ""; key(*window, Qt::Key_Return);
    require(!doctorPopup->property("reportSaved").toBool() && !doctorPopup->property("reportMessage").toString().isEmpty(), "save failure hidden");
    QTemporaryDir reportDirectory; session.reportDirectory=reportDirectory.path()+"/reports";
    tap(refresh); tap(refresh);
    require(session.reportExports == 2 && doctorPopup->property("reportSaved").toBool(), "report save duplicated or failed");
    require(QDir(session.reportDirectory).entryList({"*.json"},QDir::Files).size() == 1, "UI did not save actual report");
    focused(*window, refresh, "report result stole focus");
    require(doctorBack->mapToScene(QPointF(0,doctorBack->height())).y()<=window->height(), "report footer clipped");
    screenshot("doctor-report-large-960.png");
    window->resize(1280,800); settle(); screenshot("doctor-report-1280.png");
    window->resize(960,600); settle();
    tap(diagnosisTab); require(doctorPopup->property("page") == 0, "touch Doctor tab failed");
    tap(refresh); require(session.diagnosticsRefreshes == 2, "touch refresh did not use same backend");
    require(QMetaObject::invokeMethod(preview, "leave"), "Doctor Back route missing"); settle();
    require(!doctorPopup->property("opened").toBool() && session.controlsVisible(), "Doctor Back resumed the game");
    focused(*window, doctorAction, "Doctor Back lost Command Center row");
    session.tuning = {}; emit session.hudChanged(); key(*window, Qt::Key_Return);
    require(!doctorPopup->property("available").toBool(), "unavailable session painted healthy Doctor");
    refresh->forceActiveFocus(); key(*window, Qt::Key_Return);
    require(session.diagnosticsRefreshes == 2, "unavailable refresh dispatched");
    screenshot("doctor-unavailable-960.png");
    // Production action projection drives the actual touch/controller controls.
    using namespace nova::deck::polaris;
    nova::deck::runtime::DeckDoctorActions doctorFlow;
    auto doctorSample = *parseHostTelemetry(QJsonDocument(doctor_fixture::envelope()).toJson().toStdString());
    doctorFlow.observe(&doctorSample, true, 1000);
    const auto publishDoctor = [&](qint64 now) {
        session.tuning = doctorFlow.view(now); session.tuning["hostFresh"] = true;
        session.tuning["doctor"] = doctorSample.doctor; session.tuning["canRefreshDiagnostics"] = true;
        emit session.hudChanged(); settle();
    };
    publishDoctor(1000);
    auto* fix = root->findChild<QQuickItem*>("doctor-fix");
    auto* undo = root->findChild<QQuickItem*>("doctor-undo");
    require(fix && undo, "Doctor action controls missing");
    refresh->forceActiveFocus(); key(*window, Qt::Key_Up); focused(*window, fix, "D-pad cannot reach Auto Fix");
    require(fix->property("text").toString().contains("16.0 Mbps"), "Auto Fix hid the proposed target below the scroll fold");
    window->resize(1280, 800); settle(); screenshot("doctor-fix-1280.png");
    window->resize(960, 600); settle();
    screenshot("doctor-fix-large-960.png");
    require(root->findChild<QObject*>("doctor-proposal")->property("text").toString().contains("16.0 Mbps"), "reviewed target missing");
    key(*window, Qt::Key_Return); key(*window, Qt::Key_Return);
    require(session.doctorApplies == 1 && fix->property("text") == "Working…", "Apply duplicated or missing pending state");
    require(doctorFlow.apply(1000), "action projection fixture rejected Apply");
    ++doctorSample.live->sequence; doctorFlow.observe(&doctorSample, true, 1010);
    const auto applyRequest = doctorFlow.next(1010); require(applyRequest.has_value(), "fixture preflight failed");
    doctorFlow.complete(parseDoctorReceipt(doctor_fixture::receipt(*applyRequest), 200, *applyRequest), 1020);
    publishDoctor(1020); focused(*window, fix, "receipt update lost Apply focus");
    require(fix->property("text") == "Check result", "Apply receipt painted success or kept Apply");
    require(root->findChild<QObject*>("doctor-action-result")->property("text").toString().contains("Waiting for the encoder"), "unverified receipt claimed success");
    tap(fix); require(session.doctorChecks == 1, "touch Check result did not route");
    require(doctorFlow.check(1030), "fixture check failed");
    const auto verifyRequest = doctorFlow.next(1030); require(verifyRequest.has_value(), "fixture verify missing");
    doctorFlow.complete(parseDoctorReceipt(doctor_fixture::receipt(*verifyRequest), 200, *verifyRequest), 1040);
    auto savedDoctor = doctorFlow.checkpoint();
    nova::deck::runtime::DeckDoctorActions restartedDoctor;
    require(restartedDoctor.restore(savedDoctor,*doctorSample.live,QDateTime::currentMSecsSinceEpoch()) == nova::deck::runtime::DeckDoctorActions::Recovery::Restored, "UI recovery fixture failed");
    restartedDoctor.observe(&doctorSample,true,1040);
    session.tuning = restartedDoctor.view(1040); session.tuning["hostFresh"]=true; session.tuning["doctor"]=doctorSample.doctor;
    emit session.hudChanged(); settle();
    require(!session.tuning.value("doctorCanUndo").toBool(), "cached receipt enabled Undo");
    tap(undo); require(session.doctorUndos==0, "recovered Undo dispatched before Check");
    screenshot("doctor-recovered-large-960.png");
    publishDoctor(1040); fix->forceActiveFocus(); key(*window, Qt::Key_Right); focused(*window, undo, "D-pad cannot reach Undo");
    require(doctorBack->mapToScene(QPointF(0, doctorBack->height())).y() <= window->height() && reader->height() >= 100,
        "Doctor action receipt clipped footer or reading pane");
    screenshot("doctor-verified-undo-large-960.png");
    key(*window, Qt::Key_Return); key(*window, Qt::Key_Return); require(session.doctorUndos == 1, "Undo duplicated");
    require(doctorFlow.undo(1050), "fixture Undo failed"); const auto undoRequest = doctorFlow.next(1050);
    require(undoRequest.has_value(), "fixture Undo missing");
    doctorFlow.complete(parseDoctorReceipt(doctor_fixture::receipt(*undoRequest), 200, *undoRequest), 1060);
    publishDoctor(1060); focused(*window, undo, "Undo receipt lost focus");
    tap(undo); require(session.doctorUndos == 1, "terminal Undo dispatched");
    screenshot("doctor-undone-large-960.png");
    doctorFlow.observe(nullptr, false, 1070); publishDoctor(1070);
    tap(fix); tap(undo); require(session.doctorApplies == 1 && session.doctorUndos == 1, "stale Doctor actions dispatched");
    session.resumeInput(); settle(); require(!doctorPopup->property("opened").toBool(), "resume retained Doctor modal");
    session.showControls(); settle(); doctorAction->forceActiveFocus(); key(*window, Qt::Key_Return);
    session.transition("disconnected", false, "Disconnected."); settle();
    require(!doctorPopup->property("opened").toBool() && session.tuningWrites + session.bitrateWrites == writesBefore,
        "Doctor teardown retained modal or modified host settings");

    auto syncSettings = *nova::deck::polaris::parseHostSettings(host_settings_fixture::json(host_settings_fixture::settings()));
    syncSettings.desiredDisplay = "1920x1080x60";
    std::atomic<int> syncReads{0}, syncWrites{0};
    const bool syncProfileBusy = app.arguments().contains("--sync-profile-busy");
    std::atomic_bool holdSyncRead{false};
    QSemaphore syncReadEntered, releaseSyncRead;
    nova::deck::runtime::DeckHostSettingsController syncController;
    syncController.setPlaySettings(&settings); syncController.setWindowActive(true); syncController.setSessionActive(true);
    syncController.setTarget("fixture-host","Living Room PC",[&]() -> std::optional<nova::deck::runtime::DeckHostSettingsTarget> {
        nova::deck::runtime::DeckHostSettingsTarget t;
        t.identityValid=[] { return true; };
        t.capabilities=[] { nova::deck::polaris::DeckPolarisCapabilities c; c.clientSettings=true; return nova::deck::polaris::DeckPolarisResult<nova::deck::polaris::DeckPolarisCapabilities>{nova::deck::polaris::DeckPolarisRequestStatus::Ok,200,{},c}; };
        t.read=[&](const auto&) {
            ++syncReads;
            if (holdSyncRead) { syncReadEntered.release(); releaseSyncRead.acquire(); }
            return nova::deck::polaris::DeckPolarisResult<nova::deck::polaris::DeckHostSettings>{nova::deck::polaris::DeckPolarisRequestStatus::Ok,200,{},syncSettings};
        };
        t.idle=[](const auto&) { return nova::deck::polaris::DeckPolarisResult<bool>{nova::deck::polaris::DeckPolarisRequestStatus::Ok,200,{},false}; };
        t.writeMode=[&](const auto&,const auto&) { ++syncWrites; return nova::deck::polaris::DeckPolarisResult<nova::deck::polaris::DeckHostSettings>{}; };
        return t;
    });
    preview->setProperty("hostSettingsController",QVariant::fromValue(static_cast<QObject*>(&syncController)));
    session.transition("active",true,"Game is active."); session.showControls(); settle();
    auto* syncAction=root->findChild<QQuickItem*>("native-polaris-sync");
    auto* syncPopup=root->findChild<QObject*>("native-polaris-sync-view");
    require(syncAction && syncPopup,"Command Center Sync is missing");
    doctorAction->forceActiveFocus(); key(*window,Qt::Key_Down);
    focused(*window,root->findChild<QQuickItem*>("native-stream-tools"),"Doctor Down lost More stream tools");
    key(*window,Qt::Key_Return); focused(*window,syncAction,"tools page did not focus available Polaris Sync");
    key(*window,Qt::Key_Return);
    for(int i=0;i<100 && syncController.busy();++i) settle();
    require(syncPopup->property("opened").toBool() && syncController.state().value("readOnly").toBool() && syncReads>0,"in-game Sync did not load");
    auto* syncBack=syncPopup->findChild<QQuickItem*>("host-defaults-back");
    auto* syncRefresh=syncPopup->findChild<QQuickItem*>("host-defaults-refresh");
    auto* syncFacts=syncPopup->findChild<QQuickItem*>("host-defaults-plan");
    require(syncBack && syncRefresh && syncFacts,"Sync navigation missing");
    require(syncBack->mapToScene(QPointF(0,syncBack->height())).y()<=window->height(),"Sync footer clips at large text");
    int syncReadyBudget = 0;
    const auto readySync = [&] {
        syncReadyBudget = 100;
        session.tuning = {{"canSyncProfile",true},{"canTune",true},{"canSetBitrate",true},{"hostFresh",true},
            {"tuningKnown",true},{"tuningEnabled",true},{"appliedBitrateKbps",20000},
            {"tuningCopy","Changes save immediately. Turning tuning off holds the last confirmed bitrate."},
            {"syncVersion",session.tuning.value("syncVersion").toInt()+1}};
        emit session.hudChanged(); settle();
    };
    readySync();
    auto* syncTuning=syncPopup->findChild<QQuickItem*>("sync-live-tuning");
    auto* syncBitrate=syncPopup->findChild<QQuickItem*>("sync-live-bitrate");
    auto* syncMatch=syncPopup->findChild<QQuickItem*>("sync-profile-match");
    auto* syncSend=syncPopup->findChild<QQuickItem*>("sync-profile-send");
    auto* syncClear=syncPopup->findChild<QQuickItem*>("sync-profile-clear");
    auto* syncResult=syncPopup->findChild<QQuickItem*>("sync-result");
    auto* syncBitratePopup=syncPopup->findChild<QObject*>("sync-live-bitrate-picker");
    require(syncTuning && syncBitrate && syncMatch && syncSend && syncClear && syncResult && syncBitratePopup,"session Sync controls missing");
    SyncEvidence syncTrace(*window, session, syncController, syncMatch);
    require(syncTrace.actions(), "Sync eligibility evidence object missing");
    const auto awaitSyncReady = [&](bool clearProfile) {
        // Move readySync's existing budget to the action boundary: navigation
        // can start a profile poll without moving the focused action.
        const char* permission = clearProfile ? "canClear" : "canSend";
        while (!syncTrace.actions()->property(permission).toBool() && syncReadyBudget > 0) {
            --syncReadyBudget;
            settle();
        }
        syncTrace.record("activation-ready", 0);
        require(syncTrace.actions()->property(permission).toBool(), "Sync profile action did not become ready");
    };
    syncBack->forceActiveFocus(); key(*window,Qt::Key_Up); focused(*window,syncTuning,"Sync actions not controller accessible");
    auto* syncTitle=syncPopup->findChild<QQuickItem*>("host-settings-title");
    require(syncTitle && syncTitle->mapToScene(QPointF(0,0)).y() >= 0 &&
        syncTitle->height() >= syncTitle->implicitHeight(),"Sync title clips at large text");
    // Qt 6.10's offscreen software renderer can retain damage from the previous
    // popup frame. Request and settle a full frame before reviewing the capture.
    window->update(); settle();
    screenshot("polaris-sync-session-960-large.png");
    window->resize(1280,800); settle(); screenshot("polaris-sync-session-1280.png");
    window->resize(960,600); settle();
    key(*window,Qt::Key_Left); focused(*window,syncFacts,"Sync readings not controller accessible");
    require(syncController.refresh(),"Sync manual refresh refused");
    for(int i=0;i<100 && syncController.busy();++i) settle();
    focused(*window,syncFacts,"Sync refresh moved reading focus");
    key(*window,Qt::Key_Right); focused(*window,syncTuning,"Sync actions unreachable from readings");
    const int beforeSyncTuning = session.tuningWrites;
    key(*window,Qt::Key_Return);
    require(syncBitratePopup->property("opened").toBool() && !syncBitratePopup->property("bitratePage").toBool()
        && session.tuningWrites == beforeSyncTuning, "Sync tuning entry bypassed shared details confirmation");
    QMetaObject::invokeMethod(preview,"leave"); settle(); focused(*window,syncTuning,"Sync tuning Back lost origin");
    key(*window,Qt::Key_Down); focused(*window,syncBitrate,"live bitrate unreachable");
    key(*window,Qt::Key_Return); require(syncBitratePopup->property("opened").toBool(),"nested bitrate picker did not open");
    require(QMetaObject::invokeMethod(preview,"leave"),"nested Sync Back route missing"); settle();
    require(!syncBitratePopup->property("opened").toBool() && syncPopup->property("opened").toBool(),"Back skipped the nested editor");
    focused(*window,syncBitrate,"nested bitrate Back lost focus");
    key(*window,Qt::Key_Down); focused(*window,syncMatch,"Match Nova unreachable");
    key(*window,Qt::Key_Down); focused(*window,syncSend,"Send Nova unreachable");
    screenshot("polaris-sync-send-review-960-large.png");
    awaitSyncReady(false);
    key(*window,Qt::Key_Return);
    require(session.syncWrites==1 && session.syncHost=="fixture-host" && !session.syncClear &&
        session.syncReview==syncSettings.profileReview() && session.syncDisplay==syncController.state().value("novaDisplay").toString() &&
        session.syncBitrate==syncController.state().value("novaBitrate").toInt(),"Send Nova lost reviewed profile or device defaults");
    key(*window,Qt::Key_Return); require(session.syncWrites==1,"busy Sync sent duplicate request");
    focused(*window,syncSend,"pending Sync moved focus");
    session.tuning["syncBusy"]=false; session.tuning["tuningBusy"]=false; session.tuning["syncPhase"]="unconfirmed";
    session.tuning["syncVersion"]=session.tuning.value("syncVersion").toInt()+1;
    session.tuning["syncCopy"]="Profile saved for the next stream. The live encoder change wasn't confirmed; check the current bitrate before trying again.";
    emit session.hudChanged(); settle(); for(int i=0;i<100 && syncController.busy();++i) settle();
    focused(*window,syncSend,"Sync readback moved focus");
    require(syncResult->property("text").toString().contains("wasn't confirmed") &&
        syncBack->mapToScene(QPointF(0,syncBack->height())).y()<=window->height(),"uncertain result or footer clipped");
    screenshot("polaris-sync-unconfirmed-960-large.png");
    readySync(); key(*window,Qt::Key_Down); focused(*window,syncClear,"Clear profile unreachable");
    awaitSyncReady(true);
    tap(syncClear); require(session.syncWrites==2 && session.syncClear && session.syncDisplay.isEmpty() && session.syncBitrate==0,"touch Clear sent live settings");
    readySync();
    if (syncProfileBusy) {
        // Inject a read at the navigation seam, rather than depending on when
        // the production poll happens to fire. No timer cadence is changed.
        // The setup and final activation share this scenario's original budget.
        awaitSyncReady(false);
        holdSyncRead = true;
        require(syncController.refresh(), "controlled Sync read refused");
        require(syncReadEntered.tryAcquire(1, 1000), "controlled Sync read did not enter");
    }
    key(*window,Qt::Key_Up); key(*window,Qt::Key_Up); focused(*window,syncMatch,"Match Nova return route failed");
    if (syncProfileBusy) {
        const int calls = session.syncCalls;
        key(*window, Qt::Key_Return);
        require(syncController.busy() && !syncTrace.actions()->property("canSend").toBool() &&
            session.syncWrites == 2 && session.syncClear && session.syncCalls == calls,
            "busy Match activation invoked or submitted a profile");
        std::cout << "[OK] controlled busy Match refused: writes=2 clear=true calls=" << calls << std::endl;
        holdSyncRead = false;
        releaseSyncRead.release();
        // No event processing here: the read may finish, but only the GUI
        // controller poll can publish ready before the intended activation.
    }
    awaitSyncReady(false);
    if (syncProfileBusy)
        require(session.syncWrites == 2 && session.syncCalls == 2 && session.syncClear,
            "profile completion queued or replayed a busy activation");
    key(*window,Qt::Key_Return); require(session.syncWrites==3 && !session.syncClear,"Match Nova did not submit the explicit profile");
    if (syncProfileBusy)
        std::cout << "[OK] controlled ready Match submitted once: writes=3 clear=false calls=" << session.syncCalls
            << " remainingTicks=" << syncReadyBudget << std::endl;
    readySync(); key(*window,Qt::Key_Down); key(*window,Qt::Key_Down);
    awaitSyncReady(true);
    session.tuning["canSyncProfile"]=false; emit session.hudChanged(); settle();
    key(*window,Qt::Key_Return); require(session.syncWrites==3,"revoked authority allowed profile mutation");
    screenshot("polaris-sync-unavailable-960-large.png");
    key(*window,Qt::Key_Down); focused(*window,syncBack,"Sync footer unreachable");
    key(*window,Qt::Key_Right); focused(*window,syncRefresh,"Sync refresh unreachable");
    tap(syncRefresh); for(int i=0;i<100 && syncController.busy();++i) settle();
    require(syncReads>=3 && syncWrites==0,"session Sync used idle host mutation route");
    require(QMetaObject::invokeMethod(preview,"leave"),"Sync Back route missing"); settle();
    require(!syncPopup->property("opened").toBool() && session.controlsVisible(),"Sync Back resumed the game");
    focused(*window,syncAction,"Sync Back lost menu focus");
    tap(syncAction); settle(); session.resumeInput(); settle();
    require(!syncPopup->property("opened").toBool(),"resume retained Sync modal");
    session.showControls(); settle(); tap(syncAction); settle(); session.transition("disconnected",false,"Disconnected."); settle();
    require(!syncPopup->property("opened").toBool() && syncWrites==0,"disconnect retained Sync or changed host");
    preview->setProperty("hostSettingsController",QVariant::fromValue(static_cast<QObject*>(nullptr)));

    const int beforeCodecEdits = session.starts;
    require(QMetaObject::invokeMethod(preview, "close"), "cannot close before codec review");
    session.transition("stopped", false, "Your game has ended.");
    preview->setProperty("hostId", "codec-pc"); preview->setProperty("gameId", "codec-game");
    preview->setProperty("destinationId", "desktop");
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"hevc", true}});
    require(QMetaObject::invokeMethod(preview, "open"), "cannot open codec review");
    settle();
    auto* codec = root->findChild<QQuickItem*>("play-setup-codec");
    auto* mode = root->findChild<QQuickItem*>("play-setup-launch-mode");
    require(codec && mode, "codec setting missing");
    mode->forceActiveFocus(); key(*window, Qt::Key_Down);
    focused(*window, codec, "D-pad did not reach codec setting");
    key(*window, Qt::Key_Return); key(*window, Qt::Key_Down); key(*window, Qt::Key_Return);
    require(setup->property("plan").toMap().value("videoLabel") == "HEVC · SDR" && primary->isEnabled(), "HEVC review missing");
    focused(*window, codec, "codec choice lost return focus");
    window->resize(1280, 800); settle(); screenshot("hevc-review-1280.png");
    window->resize(960, 600); settle(); screenshot("hevc-review-large-960.png");
    tap(codec);
    auto* autoChoice = visualChild(window->contentItem(), "play-setup-choice-0");
    require(autoChoice, "Auto codec choice missing from visual tree");
    tap(autoChoice);
    require(settings.load("codec-pc", "codec-game").value("configuration").toMap().value("videoCodec") == "auto" &&
        setup->property("plan").toMap().value("videoLabel") == "HEVC · SDR", "touch Auto lost stored/effective distinction");
    codec->forceActiveFocus(); key(*window, Qt::Key_Return);
    auto* explanation = visualChild(window->contentItem(), "play-setup-choice-description");
    require(explanation && !explanation->property("truncated").toBool() && explanation->property("lineCount").toInt() > 1,
        "codec explanation clipped at large text");
    screenshot("codec-picker-large-960.png");
    preview->setProperty("streamCapabilities", QVariantMap{{"h264", true}, {"hevc", false}}); settle();
    require(!root->findChild<QObject*>("play-setup-picker")->property("opened").toBool(), "withdrawn codec left stale choices open");
    focused(*window, codec, "withdrawn codec lost return focus");
    require(setup->property("plan").toMap().value("videoLabel") == "H.264 · SDR" &&
        setup->property("plan").toMap().value("codecDetail").toString().contains("Auto selected H.264"), "Auto fallback was not disclosed");
    key(*window, Qt::Key_Return); key(*window, Qt::Key_Down); key(*window, Qt::Key_Down); key(*window, Qt::Key_Return);
    require(!primary->isEnabled() && !setup->property("plan").toMap().value("reason").toString().isEmpty(), "unavailable explicit HEVC remained playable");
    screenshot("codec-unavailable-large-960.png");
    require(session.starts == beforeCodecEdits &&
        nova::deck::runtime::DeckPlaySettings(directory.filePath("play.ini")).load("codec-pc", "codec-game")
            .value("configuration").toMap().value("videoCodec") == "hevc", "codec review launched host or lost persisted preference");

    require(settings.saveChoice("codec-pc", "codec-game", {{"launchMode", "headless_stream"}}), "cannot prepare retired mode");
    preview->setProperty("launchPolicy", QVariantMap{{"known", true}, {"hostDefault", "desktop_display"}, {"allowed", QVariantList{"desktop_display"}}});
    require(QMetaObject::invokeMethod(preview, "close") && QMetaObject::invokeMethod(preview, "open"), "cannot reopen retired mode review");
    settle();
    const auto retired = settings.load("codec-pc", "codec-game").value("configuration").toMap();
    require(retired.value("launchMode") == "default" && retired.value("videoCodec") == "hevc" &&
        !setup->property("notice").toString().isEmpty() && setup->property("error").toString().isEmpty(),
        "retiring a launch mode reset the codec or failed to save");

    const auto mirrorPolicy = preview->property("launchPolicy");
    preview->setProperty("launchPolicy", QVariantMap{{"known", true}, {"followsHostDefault", true},
        {"hostDefault", "headless_stream"}, {"allowed", QVariantList{"headless_stream"}}});
    settle();
    require(setup->property("planHeadline").toString() == "Private Stream",
        "a game following the private host route promised to play on the desktop");
    preview->setProperty("launchPolicy", mirrorPolicy);
    settle();
    require(setup->property("planHeadline").toString() == "Mirror Desktop",
        "the plan did not name the host's desktop mirror");
    preview->setProperty("launchPolicy", QVariantMap{{"known", false}});
    settle();
    require(setup->property("planHeadline").toString() == "Host default",
        "a host that supplied no route was shown as a desktop mirror");

    // Per-app refusal outranks a mode which is generally available on the PC.
    preview->setProperty("launchPolicy", QVariantMap{{"known", true}, {"hostDefault", "windowed_stream"},
        {"followsHostDefault", false}, {"defaultAvailable", false},
        {"unavailableReason", "The app's compositor is unavailable."}, {"allowed", QVariantList{}}});
    settle();
    require(!setup->property("launchModeAllowed").toBool(), "an explicitly unavailable app default remained accepted");
    preview->setProperty("launchPolicy", QVariantMap{{"known", true}, {"hostDefault", "windowed_stream"},
        {"followsHostDefault", false}, {"defaultAvailable", true}, {"allowed", QVariantList{"windowed_stream"}}});
    settle();
    require(setup->property("launchChoices").toList().front().toMap().value("label") == "App default",
        "a fixed app pin was labelled Host default");
    require(setup->property("planHeadline").toString() == "Private Stream (GPU-native)",
        "a fixed private app pin was presented as Play on Desktop");

    // The launch's real steps and its time, from the phases the session reports (#422).
    preview->setProperty("attempted", true);
    auto* startupSteps = root->findChild<QQuickItem*>("native-startup-steps");
    auto* startupElapsed = root->findChild<QQuickItem*>("native-startup-elapsed");
    require(startupSteps && startupElapsed, "startup steps missing");
    const auto stepsRead = [&] { return startupSteps->property("text").toString(); };
    session.automaticAttempt = 0;
    session.transition("preparing", true, "Preparing the selected game…"); settle();
    require(startupSteps->isVisible() && startupElapsed->isVisible(), "a launch hid its steps or time");
    require(stepsRead() == QString::fromUtf8("● Contacting the PC\n○ Starting the game\n○ Waiting for video"), "preparing read the wrong step");
    session.transition("launching", true, "Starting or resuming the selected game…"); settle();
    require(stepsRead() == QString::fromUtf8("✓ Contacting the PC\n● Starting the game\n○ Waiting for video"), "launching read the wrong step");
    session.transition("connecting", true, "Connecting video and audio…"); settle();
    require(stepsRead() == QString::fromUtf8("✓ Contacting the PC\n✓ Starting the game\n● Waiting for video"), "connecting read the wrong step");
    { QEventLoop wait; QTimer::singleShot(1200, &wait, &QEventLoop::quit); wait.exec(); }
    require(startupElapsed->property("text").toString().endsWith(" s elapsed") && !startupElapsed->property("text").toString().startsWith("0 "),
        "the elapsed line did not count");
    session.automaticAttempt = 1;
    session.transition("connecting", true, "Reconnecting…"); settle();
    require(!startupSteps->isVisible(), "a reconnect was presented as a launch");
    session.automaticAttempt = 0;

    // Hiding the two decorations must not hide menu access, diagnostics or
    // controller recovery. Exercise the actual Appearance controls at 130%/960.
    preview->setProperty("attempted", true);
    session.transition("active", true, "Your game is connected.");
    require(!startupSteps->isVisible() && !startupElapsed->isVisible(), "the steps stayed up over a stream");
    session.showControls(); settle();
    auto* appearance = root->findChild<QObject*>("appearance-settings-popup");
    require(appearance && QMetaObject::invokeMethod(appearance, "open"), "cannot open stream appearance");
    settle();
    auto* buttonToggle = root->findChild<QQuickItem*>("appearance-command-center-button");
    auto* menuOpacity = root->findChild<QQuickItem*>("appearance-menu-opacity");
    auto* hintToggle = root->findChild<QQuickItem*>("appearance-shortcut-hint");
    auto* hint = root->findChild<QQuickItem*>("native-controller-hint");
    auto* shortcut = root->findChild<QQuickItem*>("native-controller-shortcut");
    require(buttonToggle && menuOpacity && hintToggle && hint && shortcut, "missing stream overlay preferences");
    buttonToggle->forceActiveFocus(); settle();
    screenshot("stream-appearance-large-960.png");
    key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Down);
    focused(*window, menuOpacity, "button toggle lost D-pad path to menu opacity");
    key(*window, Qt::Key_Down);
    focused(*window, hintToggle, "button toggle lost D-pad path to shortcut toggle");
    key(*window, Qt::Key_Escape);
    session.resumeInput(); settle();
    require(!controls->isVisible() && hint->isVisible() && shortcut->isVisible(), "button/hint cannot be hidden independently");
    screenshot("stream-shortcut-glyphs-large-960.png");
    players.connected = false; emit players.playersChanged(); settle();
    require(controls->isVisible() && !hint->isVisible(), "controller shortcut covered keyboard and mouse play");
    players.connected = true; emit players.playersChanged(); settle();
    require(!controls->isVisible() && hint->isVisible(), "reconnecting changed the saved overlay preferences");
    key(*window, Qt::Key_Escape);
    require(session.controlsVisible(), "hidden touch button blocked menu access");
    QMetaObject::invokeMethod(appearance, "open"); settle();
    hintToggle->forceActiveFocus(); key(*window, Qt::Key_Return);
    key(*window, Qt::Key_Up);
    focused(*window, menuOpacity, "shortcut toggle lost D-pad return path to menu opacity");
    key(*window, Qt::Key_Up);
    focused(*window, buttonToggle, "shortcut toggle lost D-pad return path");
    key(*window, Qt::Key_Escape);
    session.resumeInput(); settle();
    require(!controls->isVisible() && !hint->isVisible(), "hidden decorations remained over the game");
    screenshot("stream-overlays-hidden-large-960.png");
    QQmlEngine freshEngine;
    QQmlComponent saved(&freshEngine);
    saved.setData(imports + R"(QtObject {
        property bool menu: NovaStreamPreferences.commandCenterButton
        property bool hint: NovaStreamPreferences.shortcutHint
    })", QUrl());
    std::unique_ptr<QObject> savedState(saved.create());
    require(savedState && !savedState->property("menu").toBool() && !savedState->property("hint").toBool(),
        "hidden preferences did not survive a new engine");
    session.inputNotice = "Release the buttons, sticks and triggers to continue.";
    emit session.controlsChanged(); settle();
    require(hint->isVisible() && !shortcut->isVisible(), "hidden shortcut also hid the held-input notice");
    session.inputNotice.clear(); emit session.controlsChanged();
    players.connected = false; emit players.playersChanged(); settle();
    require(controls->isVisible() && !hint->isVisible(), "controller removal lost the touch escape route");
    tapItem(controls);
    require(session.controlsVisible(), "touch escape no longer opens Command Center");
    players.connected = true; emit players.playersChanged();
    QMetaObject::invokeMethod(appearance, "open"); settle();
    buttonToggle->forceActiveFocus(); settle(); tapItem(buttonToggle);
    hintToggle->forceActiveFocus(); settle(); tapItem(hintToggle);
    key(*window, Qt::Key_Escape);
    session.resumeInput(); settle();
    require(controls->isVisible() && hint->isVisible(), "touch toggles did not restore decorations");
    screenshot("stream-deck-glyphs-large-960.png");
    window->resize(1280, 800); settle();
    screenshot("stream-deck-glyphs-large-1280.png");
    std::cout << "Native QML passed: stream review, lifecycle, hideable overlays, Deck glyphs, preference persistence and menu recovery\n";
}
