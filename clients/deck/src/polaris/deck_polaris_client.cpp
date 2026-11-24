#include "polaris/deck_polaris_client.h"
#include "generated/polaris_v1_contract.h"
#include "polaris/deck_session_events.h"

#include <QByteArray>
#include <QCryptographicHash>
#include <QRegularExpression>
#include <QEventLoop>
#include <QJsonArray>
#include <QSet>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QObject>
#include <QSslCertificate>
#include <QSslConfiguration>
#include <QSslError>
#include <QSslKey>
#include <QSslSocket>
#include <QString>
#include <QTimer>
#include <QUrl>

#include <memory>
#include <cmath>
#include <algorithm>
#include <set>
#include <utility>

namespace nova::deck::polaris {
namespace v1 = ::polaris::contract::v1;

namespace {

std::string toStd(const QString& value) {
    return value.toStdString();
}

// A host's name for a launch mode, held to the rule Deck's host settings apply to the same label: a string of
// at most 400 characters, without control characters, that is not blank. Anything else names nothing, and the
// mode keeps Nova's name; the mode itself stays exactly as available as before.
std::string launchModeLabel(const QJsonValue& value) {
    if (!value.isString()) return {};
    const auto label = value.toString();
    if (label.size() > 400 || label.trimmed().isEmpty()) return {};
    for (const auto c : label) if (c.unicode() < 32 || c.unicode() == 127) return {};
    return toStd(label);
}

std::vector<std::string> stringList(const QJsonValue& value) {
    std::vector<std::string> items;
    for (const auto& entry : value.toArray()) {
        if (entry.isString()) {
            items.push_back(toStd(entry.toString()));
        }
    }
    return items;
}

std::optional<QJsonObject> parseObject(const std::string_view json) {
    QJsonParseError error{};
    const auto document = QJsonDocument::fromJson(QByteArray(json.data(), static_cast<int>(json.size())), &error);
    if (error.error != QJsonParseError::NoError || !document.isObject()) {
        return std::nullopt;
    }
    return document.object();
}

DeckDisplayPlanner parseDisplayPlanner(const QJsonValue& value) {
    const auto object = value.toObject();
    if (!object.value(v1::display_planner::available).isBool() || !object.value(v1::display_planner::available).toBool() ||
        !object.value(v1::display_planner::choices).isArray() || object.value(v1::display_planner::choices).toArray().size() > 32) return {};
    DeckDisplayPlanner planner{true, {}};
    std::set<QString> ids;
    const auto recommended = object.value(v1::display_planner::recommended_id).toString().trimmed();
    static const QRegularExpression modePattern("^([0-9]{3,5})[xX]([0-9]{3,5})[xX]([0-9]{1,3}(?:\\.[0-9]{1,3})?)$");
    for (const auto& entry : object.value(v1::display_planner::choices).toArray()) {
        if (!entry.isObject()) continue;
        const auto choice = entry.toObject();
        const auto id = choice.value(v1::display_planner_choice::id).toString().trimmed();
        if (id.isEmpty() || id.size() > 64) continue;
        if (!ids.insert(id).second) return {}; // Ambiguous recommendation IDs are not usable hints.
        const auto safe = choice.value(v1::display_planner_choice::safe), hidden = choice.value(v1::display_planner_choice::hidden);
        if ((!safe.isUndefined() && (!safe.isBool() || !safe.toBool())) ||
            (!hidden.isUndefined() && (!hidden.isBool() || hidden.toBool()))) continue;
        const auto mode = choice.value(v1::display_planner_choice::target_mode).toString().trimmed();
        if (mode.size() > 32) continue;
        const auto parsed = modePattern.match(mode);
        if (!parsed.hasMatch() || parsed.captured(3).toDouble() <= 0) continue;
        const int width = parsed.captured(1).toInt(), height = parsed.captured(2).toInt();
        if (!supportedDeckResolution(width, height)) continue;
        const auto advanced = choice.value(v1::display_planner_choice::advanced), custom = choice.value(v1::display_planner_choice::custom);
        if ((!advanced.isUndefined() && !advanced.isBool()) || (!custom.isUndefined() && !custom.isBool())) continue;
        // A planner's trailing rate is a host suggestion, not a stream FPS pin.
        planner.choices.push_back({width, height, toStd(choice.value(v1::display_planner_choice::title).toString().left(96)),
            toStd(choice.value(v1::display_planner_choice::reason).toString(choice.value(v1::display_planner_choice::intent).toString()).left(240)),
            id == (recommended.isEmpty() ? QStringLiteral("balanced") : recommended), advanced.toBool(), custom.toBool()});
    }
    return planner;
}

DeckGameTime parseGameTime(const QJsonObject& game) {
    const auto seconds = [](const QJsonValue& value, bool allowZero) -> std::optional<std::int64_t> {
        if (!value.isDouble()) return {};
        const auto number = value.toDouble();
        // Keep exact integer seconds through the QVariant/JavaScript boundary.
        if (!std::isfinite(number) || number < (allowZero ? 0 : 1) ||
            number > 9007199254740991.0 || std::floor(number) != number) return {};
        return static_cast<std::int64_t>(number);
    };
    const auto played = game.value(v1::game::play_time).toObject();
    const auto beat = game.value(v1::game::beat_time).toObject();
    DeckGameTime time;
    time.playedSeconds = seconds(played.value("seconds"), true);
    if (time.playedSeconds) time.playSource = toStd(played.value("source").toString().trimmed().left(64));
    time.mainSeconds = seconds(beat.value("main_seconds"), false);
    time.extrasSeconds = seconds(beat.value("extras_seconds"), false);
    time.completionistSeconds = seconds(beat.value("completionist_seconds"), false);
    if (time.mainSeconds || time.extrasSeconds || time.completionistSeconds)
        time.matchedName = toStd(beat.value("matched_name").toString().trimmed().left(256));
    return time;
}

DeckPolarisGame parseGame(const QJsonObject& object) {
    DeckPolarisGame game;
    game.id = toStd(object.value(v1::game::id).toString());
    // Polaris emits app_id as a string; the fixture and older hosts use a number.
    const auto appId = object.value(v1::game::app_id);
    game.appId = appId.isString() ? appId.toString().toInt() : appId.toInt();
    game.name = toStd(object.value(v1::game::name).toString());
    game.source = toStd(object.value(v1::game::source).toString());
    game.platform = toStd(object.value(v1::game::platform).toString());
    game.runtime = toStd(object.value(v1::game::runtime).toString());
    game.platformLabel = toStd(object.value(v1::game::platform_label).toString());
    game.runtimeLabel = toStd(object.value(v1::game::runtime_label).toString());
    game.steamAppid = toStd(object.value(v1::game::steam_appid).toString());
    game.category = toStd(object.value(v1::game::category).toString());
    game.coverUrl = toStd(object.value(v1::game::cover_url).toString());
    game.steamBigPicture = object.value(v1::game::steam_big_picture).toBool();
    const auto posterAvailable = object.value(v1::game::poster_available);
    if (posterAvailable.isBool()) game.posterAvailable = posterAvailable.toBool();
    game.installed = object.value(v1::game::installed).toBool(true);
    game.hdrSupported = object.value(v1::game::hdr_supported).toBool(false);
    game.displayPlanner = parseDisplayPlanner(object.value(v1::game::display_planner));
    const auto lastLaunched = object.value(v1::game::last_launched).toDouble(0);
    // Polaris reports epoch seconds; bound to JavaScript Date's range before
    // converting or multiplying by 1000 for presentation.
    game.lastLaunched = lastLaunched > 0 && lastLaunched <= 8640000000000.0
        ? static_cast<long long>(lastLaunched) : 0;
    game.genres = stringList(object.value(v1::game::genres));
    game.gameTime = parseGameTime(object);
    const auto context = object.value(v1::space_library_game::space).toObject();
    game.spaceId = context.value(v1::space_ref::id).toString().toStdString();
    game.spaceName = context.value(v1::space_ref::name).toString().toStdString();

    const auto launchMode = object.value(v1::game::launch_mode).toObject();
    game.launchPreferredMode = toStd(launchMode.value(v1::launch_mode::preferred_mode).toString());
    game.launchRecommendedMode = toStd(launchMode.value(v1::launch_mode::recommended_mode).toString());
    game.launchAllowedModes = stringList(launchMode.value(v1::launch_mode::allowed_modes));
    game.launchModeReason = toStd(launchMode.value(v1::launch_mode::mode_reason).toString());
    const auto contract = object.value(v1::game::launch_mode);
    game.launchContractValid = contract.isUndefined() || contract.isObject();
    game.launchFollowsHostDefault = launchMode.value(v1::launch_mode::follows_host_default) != QJsonValue(false);
    game.launchAsPresent = launchMode.contains(v1::launch_mode::launch_as) || launchMode.contains(v1::launch_mode::launch_as_available) ||
        launchMode.contains(v1::launch_mode::launch_as_unavailable_reason);
    if (game.launchAsPresent) {
        const auto pin = launchMode.value(v1::launch_mode::launch_as);
        game.launchAs = toStd(pin.toString());
        const auto available = launchMode.value(v1::launch_mode::launch_as_available);
        if (available.isBool()) game.launchAsAvailable = available.toBool();
        game.launchAsUnavailableReason = toStd(launchMode.value(v1::launch_mode::launch_as_unavailable_reason).toString());
        game.launchContractValid = game.launchContractValid && pin.isString() &&
            (game.launchAs == "host_default" || isSessionLaunchMode(game.launchAs));
        game.launchFollowsHostDefault = game.launchAs == "host_default";
    }
    const auto allowed = launchMode.value(v1::launch_mode::allowed_modes);
    if (!allowed.isUndefined()) {
        game.launchContractValid = game.launchContractValid && allowed.isArray();
        std::set<std::string> seen;
        for (const auto& mode : allowed.toArray()) {
            const auto normalized = normalizeLaunchMode(toStd(mode.toString()));
            if (!mode.isString() || normalized.empty() || !seen.insert(normalized).second)
                game.launchContractValid = false;
        }
    }

    const auto steamLaunch = object.value(v1::game::steam_launch).toObject();
    game.steamLaunchAvailable = steamLaunch.value(v1::steam_launch::available).toBool(false);
    const auto lifecycle = object.value(v1::game::steam_lifecycle).toObject();
    if (lifecycle.value("keep_in_host_virtual_display").isBool() && lifecycle.value("keep_in_desktop_display").isBool()) {
        game.steamKeepVirtual = lifecycle.value("keep_in_host_virtual_display").toBool();
        game.steamKeepMirror = lifecycle.value("keep_in_desktop_display").toBool();
    }
    game.steamLaunchMode = toStd(steamLaunch.value(v1::steam_launch::mode).toString());
    game.steamLaunchRecommendedMode = toStd(steamLaunch.value(v1::steam_launch::recommended_mode).toString());
    game.steamLaunchAllowedModes = stringList(steamLaunch.value(v1::steam_launch::allowed_modes));
    game.steamLaunchModeReason = toStd(steamLaunch.value(v1::steam_launch::mode_reason).toString());
    const auto artwork = object.value(v1::game::artwork).toObject();
    const auto version = artwork.value("version");
    const auto revision = artwork.value("revision").toString();
    static const QRegularExpression safeId(QStringLiteral("^[A-Za-z0-9][A-Za-z0-9._-]{0,255}$"));
    if ((version.isUndefined() || (version.isDouble() && version.toDouble() == 1)) && revision.size() <= 256 &&
        safeId.match(QString::fromStdString(game.id)).hasMatch()) {
        game.artwork.revision = toStd(revision);
        const auto assets = artwork.value("assets").toObject();
        const auto assetPath = [&](const QString& kind) -> std::string {
            const auto asset = assets.value(kind).toObject();
            if (!asset.value("cached").toBool(false)) return {};
            const auto path = asset.value("url").toString().trimmed();
            const auto expected = QString("/polaris/v1/games/%1/%2/%3").arg(QString::fromStdString(game.id),
                spaceGameIdentity(game.id) ? "space-artwork" : "artwork", kind);
            const QRegularExpression allowed("^" + QRegularExpression::escape(expected) + "(?:\\?revision=[A-Za-z0-9._~-]{1,128})?$");
            // Only the selected game's fixed read routes. No foreign origins,
            // candidate/edit routes, traversal, redirects or cross-game assets.
            return allowed.match(path).hasMatch() ? toStd(path) : std::string{};
        };
        game.artwork.poster = assetPath("poster");
        game.artwork.hero = assetPath("hero");
        game.artwork.logo = assetPath("logo");
        game.artwork.icon = assetPath("icon");
        const auto custom = artwork.value("override").toObject();
        const auto active = custom.value("active");
        if (active.isBool()) game.artwork.customMatch = active.toBool();
        if (game.artwork.customMatch.value_or(false)) {
            const auto kinds = custom.value("kinds").toArray();
            for (const auto *kind : {"poster", "hero", "logo", "icon"}) {
                if (kinds.contains(QLatin1String(kind))) game.artwork.customKinds.emplace_back(kind);
            }
        }
        const auto transform = custom.value("logo_transform").toObject();
        const auto number = [&](const char* name, double low, double high, double fallback) {
            const auto value = transform.value(name);
            return value.isDouble() && std::isfinite(value.toDouble()) && value.toDouble() >= low && value.toDouble() <= high
                ? value.toDouble() : fallback;
        };
        game.artwork.logoScale = number("scale", 0.25, 4.0, 1.0);
        game.artwork.logoX = number("x", 0.0, 1.0, 0.5);
        game.artwork.logoY = number("y", 0.0, 1.0, 0.5);
    }
    QJsonArray artworkIdentity{QString::fromStdString(game.coverUrl), QString::fromStdString(game.artwork.revision),
        QString::fromStdString(game.artwork.poster), QString::fromStdString(game.artwork.hero),
        QString::fromStdString(game.artwork.logo), QString::fromStdString(game.artwork.icon)};
    if (game.posterAvailable.has_value() && !isSpaceGame(game.id)) artworkIdentity.append(*game.posterAvailable);
    game.artwork.key = QCryptographicHash::hash(QJsonDocument(artworkIdentity).toJson(QJsonDocument::Compact),
        QCryptographicHash::Sha256).toHex().toStdString();
    // A missing/unreadable host mode catalog cannot erase the app's own refusal.
    game.launchPolicy = launchModePolicy(game, {});
    return game;
}

bool sameCertificate(const QSslCertificate& peer, const QSslCertificate& pinned) {
    return !peer.isNull() && !pinned.isNull() && peer.toDer() == pinned.toDer();
}

} // namespace

std::string normalizeLaunchMode(std::string_view value) {
    const auto mode = QString::fromUtf8(value.data(), static_cast<qsizetype>(value.size())).trimmed().toLower();
    if (mode == "headless") return "headless_stream";
    if (mode == "virtual_display") return "host_virtual_display";
    if (mode == "host_display") return "desktop_display";
    if (mode == "gpu_native" || mode == "gpu-native") return "windowed_stream";
    for (const auto* known : {"headless_stream", "host_virtual_display", "desktop_display", "desktop_takeover",
            "windowed_stream", "gamescope_stream", "headless_dongle"})
        if (mode == known) return known;
    return {};
}

bool isSessionLaunchMode(std::string_view value) {
    return value != "headless_dongle" && !value.empty() && normalizeLaunchMode(value) == value;
}

std::optional<DeckLaunchModeCatalog> parseLaunchModeCatalog(std::string_view json) {
    const auto root = parseObject(json);
    if (!root) return {};
    const auto object = root->contains("client_settings") ? root->value("client_settings").toObject() : *root;
    if (!object.value("version").isDouble() || object.value("version").toDouble() != 1 ||
        !object.value("desired").isObject() || !object.value("effective").isObject()) return {};
    const auto modes = object.value("capabilities").toObject().value("modes");
    if (!modes.isArray() || modes.toArray().isEmpty() || modes.toArray().size() > 16) return {};
    DeckLaunchModeCatalog catalog;
    std::set<std::string> seen;
    for (const auto& value : modes.toArray()) {
        if (!value.isObject()) return {};
        const auto mode = value.toObject();
        const auto id = normalizeLaunchMode(toStd(mode.value(v1::client_settings_mode_option::value).toString()));
        const auto overridable = mode.value(v1::client_settings_mode_option::session_overridable);
        if (id.empty() || !seen.insert(id).second || !mode.value(v1::client_settings_mode_option::available).isBool() ||
            (!overridable.isUndefined() && !overridable.isBool())) return {};
        catalog.modes.push_back({id, mode.value(v1::client_settings_mode_option::available).toBool(), overridable.toBool(true),
            launchModeLabel(mode.value(v1::client_settings_mode_option::label))});
    }
    catalog.desired = normalizeLaunchMode(toStd(object.value("desired").toObject().value("stream_display_mode").toString()));
    catalog.effective = normalizeLaunchMode(toStd(object.value("effective").toObject().value("stream_display_mode").toString()));
    if (!seen.contains(catalog.desired) || !seen.contains(catalog.effective)) return {};
    return catalog;
}

DeckLaunchModePolicy launchModePolicy(const DeckPolarisGame& game, const DeckLaunchModeCatalog& catalog) {
    // The host's names for its catalog modes, so a mode is named the same here as in its own settings.
    std::vector<std::pair<std::string, std::string>> labels;
    for (const auto& mode : catalog.modes) if (!mode.label.empty()) labels.emplace_back(mode.value, mode.label);
    // A per-app refusal takes precedence even when this mode is generally available.
    if (game.launchAsPresent && (!game.launchContractValid || game.launchAsAvailable != true)) {
        DeckLaunchModePolicy denied;
        denied.known = true;
        denied.followsHostDefault = game.launchFollowsHostDefault;
        denied.hostDefault = game.launchAs;
        denied.defaultAvailable = false;
        denied.unavailableReason = game.launchAsUnavailableReason.empty() ?
            "Polaris cannot run this app's Launch As mode." : game.launchAsUnavailableReason;
        denied.labels = std::move(labels);
        return denied;
    }
    if (!game.launchContractValid || game.id.starts_with("space.")) return {};
    DeckLaunchModePolicy result{!catalog.modes.empty(), catalog.desired, {}};
    result.followsHostDefault = game.launchFollowsHostDefault;
    if (!result.followsHostDefault) result.hostDefault = game.launchAsPresent ? game.launchAs : normalizeLaunchMode(game.launchRecommendedMode);
    if (game.launchAsPresent && !result.followsHostDefault && !catalog.modes.empty()) {
        result.defaultAvailable = std::any_of(catalog.modes.begin(), catalog.modes.end(),
            [&](const auto& mode) { return mode.value == result.hostDefault && mode.available; });
        if (!result.defaultAvailable) result.unavailableReason = "This app's Launch As mode is unavailable on this PC.";
    }
    for (const auto& mode : catalog.modes) {
        if (!mode.available || !mode.sessionOverridable || !isSessionLaunchMode(mode.value)) continue;
        if (game.launchAsPresent && game.launchAs != "host_default" && game.launchAs != "desktop_display" && mode.value != game.launchAs) continue;
        if (!game.launchAllowedModes.empty() && std::none_of(game.launchAllowedModes.begin(), game.launchAllowedModes.end(),
            [&](const auto& allowed) { return normalizeLaunchMode(allowed) == mode.value; })) continue;
        result.allowed.push_back(mode.value);
    }
    result.labels = std::move(labels);
    return result;
}

std::string_view describe(const DeckPolarisRequestStatus status) {
    switch (status) {
    case DeckPolarisRequestStatus::Ok:
        return "ok";
    case DeckPolarisRequestStatus::InvalidIdentity:
        return "invalid-identity";
    case DeckPolarisRequestStatus::Unreachable:
        return "unreachable";
    case DeckPolarisRequestStatus::Timeout:
        return "timeout";
    case DeckPolarisRequestStatus::CertMismatch:
        return "cert-mismatch";
    case DeckPolarisRequestStatus::Unauthorized:
        return "unauthorized";
    case DeckPolarisRequestStatus::HttpError:
        return "http-error";
    case DeckPolarisRequestStatus::MalformedBody:
        return "malformed-body";
    }
    return "unknown";
}

std::optional<DeckDesktopSteam> parseDesktopSteam(std::string_view json) {
    const auto object = parseObject(json);
    if (!object || object->value("version").toInt(-1) != 1 || !object->value("status").isBool()) return {};
    DeckDesktopSteam state;
    state.state = object->value("state").toString().toStdString();
    if (state.state == "unavailable" && !object->value("status").toBool()) {
        state.message = object->value("error").toString().left(400).toStdString(); return state;
    }
    if (!state.available() || !object->value("status").toBool() || !object->value("revision").isString() ||
        object->value("revision").toString().isEmpty() || !object->value("game_active").isBool() ||
        !object->value("effective_keep_running").isBool()) return {};
    state.revision = object->value("revision").toString().toStdString();
    state.gameActive = object->value("game_active").toBool();
    state.effectiveKeepRunning = object->value("effective_keep_running").toBool();
    state.accepted = object->value("accepted").toBool(false);
    return state;
}

std::optional<DeckHostPower> parseHostPower(std::string_view json) {
    const auto object = parseObject(json);
    if (!object) return {};
    DeckHostPower power;
    power.supported = object->value(v1::host_power::sleep_supported).toBool(false);
    power.enabled = object->value(v1::host_power::sleep_enabled).toBool(false);
    power.permitted = object->value(v1::host_power::sleep_permitted).toBool(false);
    power.blockedMessage = object->value(v1::host_power::sleep_blocked_message).toString().simplified().left(400).toStdString();
    power.lastOutcome = object->value(v1::host_power::last_sleep_outcome).toString().left(64).toStdString();
    power.lastMessage = object->value(v1::host_power::last_sleep_message).toString().simplified().left(400).toStdString();
    power.lastAt = object->value(v1::host_power::last_sleep_at).toInteger(0);
    return power;
}

std::optional<DeckPolarisCapabilities> parseCapabilities(const std::string_view json) {
    const auto object = parseObject(json);
    if (!object) {
        return std::nullopt;
    }
    DeckPolarisCapabilities capabilities;
    capabilities.server = toStd(object->value(QStringLiteral("server")).toString());
    capabilities.version = toStd(object->value(QStringLiteral("version")).toString());
    const auto features = object->value(QStringLiteral("features")).toObject();
    capabilities.liveMediaTelemetry = features.value("live_media_telemetry_v1") == true;
    capabilities.gameLibrary = features.value(QStringLiteral("game_library")).toBool(false);
    capabilities.sessionLifecycle = features.value(QStringLiteral("session_lifecycle")).toBool(false);
    capabilities.clientSettings = features.value(QStringLiteral("client_settings_v1")).toBool(false);
    capabilities.resolvedProfileProvenance = features.value(QStringLiteral("resolved_profile_provenance_v1")).toBool(false);
    capabilities.expectedTopologyAssertion = features.value(QStringLiteral("expected_topology_assertion_v1")).toBool(false);
    capabilities.hostSleep = features.value("host_sleep_v1").toBool(false);
    capabilities.spaces = features.value("spaces_v1").toBool(false);
    capabilities.pyrowaveAdvice = features.value("pyrowave_advice_v1") == true;
    capabilities.bitrateUnitsV1 = features.value("bitrate_units_v1") == true;
    capabilities.streamCapabilities.manualMaximumKbps = manualBitrateMaximum(features.value("manual_bitrate_max_kbps"));
    capabilities.hostPower = *parseHostPower(QJsonDocument(object->value("host_power").toObject()).toJson().toStdString());
    const auto capture = object->value(QStringLiteral("capture")).toObject();
    capabilities.captureBackend = toStd(capture.value(QStringLiteral("backend")).toString());
    capabilities.codecs = stringList(capture.value(QStringLiteral("codecs")));
    auto& stream = capabilities.streamCapabilities;
    const auto unavailable = capture.value("pyrowave_unavailable").toObject();
    const auto reason=unavailable.value("reason"), message=unavailable.value("message");
    if (reason.isString() && message.isString()) {
        const auto code=reason.toString(), words=message.toString();
        bool valid=!code.isEmpty() && code.size()<=80 && !words.isEmpty() && words.size()<=4096;
        for (const auto c : code) valid &= (c>=QLatin1Char('a') && c<=QLatin1Char('z')) ||
            (c>=QLatin1Char('0') && c<=QLatin1Char('9')) || c==QLatin1Char('_');
        for (const auto c : words) if (c.unicode()<32 && c!=QLatin1Char('\n') && c!=QLatin1Char('\r') && c!=QLatin1Char('\t')) valid=false;
        if (valid) { stream.pyrowaveUnavailableReason=code.toStdString(); stream.pyrowaveUnavailableMessage=words.toStdString(); }
    }
    if (object->contains("capture") && !object->value("capture").isObject()) stream.valid = false;
    if (capture.contains("codecs")) {
        const auto codecs = capture.value("codecs");
        stream.h264 = false;
        if (!codecs.isArray() || codecs.toArray().size() > 16) stream.valid = false;
        for (const auto& codec : codecs.toArray()) {
            if (!codec.isString() || codec.toString().size() > 64) stream.valid = false;
            if (codec.toString().trimmed().compare("h264", Qt::CaseInsensitive) == 0) stream.h264 = true;
            if (codec.toString().trimmed().compare("hevc", Qt::CaseInsensitive) == 0) stream.hevc = true;
#ifdef NOVA_DECK_BUILD_PYROWAVE
            if (codec.toString() == "pyrowave" && (!capture.contains("pyrowave_bitstream") ||
                capture.value("pyrowave_bitstream").toString() == "pyrowave-186f0393-sdr420-v1"))
                stream.pyrowave = true;
#endif
        }
    }
    if (capture.contains("max_fps")) {
        const auto fps = capture.value("max_fps");
        const auto maximum = fps.toDouble();
        if (!fps.isDouble() || !std::isfinite(maximum) || maximum <= 0 || maximum > 1000) stream.valid = false;
        else stream.maxFps = maximum;
    }
    return capabilities;
}

std::optional<DeckPolarisGamesPage> parseGamesPage(const std::string_view json) {
    const auto object = parseObject(json);
    if (!object) {
        return std::nullopt;
    }
    const auto gamesValue = object->value(v1::space_library::games);
    if (!gamesValue.isArray()) {
        return std::nullopt;
    }
    DeckPolarisGamesPage page;
    for (const auto& entry : gamesValue.toArray()) {
        if (!entry.isObject()) {
            continue;
        }
        const auto fields = entry.toObject();
        auto game = parseGame(fields);
        const auto space = spaceGameIdentity(game.id);
        if (game.id.starts_with("space.") || fields.contains("space")) {
            const auto context = fields.value("space").toObject();
            const auto name = QString::fromStdString(game.spaceName);
            if (!space || game.appId != kSpaceAppId || game.spaceId != space->spaceId ||
                context.value(v1::space_ref::target).toString().toStdString() != space->target || name.trimmed().isEmpty() ||
                name.toUtf8().size() > 128 || std::any_of(name.begin(), name.end(), [](QChar c) { return c.unicode() < 32 || c.unicode() == 127; })) return {};
        }
        if (game.id.empty() || game.name.empty()) {
            continue;
        }
        page.games.push_back(std::move(game));
    }
    page.total = object->value(v1::space_library::total).toInt(static_cast<int>(page.games.size()));
    return page;
}

std::optional<DeckSessionVrrHostPacing> parseSessionVrrHostPacing(const QJsonObject& o) {
    const auto fresh = o.value(v1::session_vrr_host_pacing::fresh);
    const auto state = o.value(v1::session_vrr_host_pacing::state);
    if (!fresh.isBool() || !state.isString() || state.toString().isEmpty() || state.toString().size() > 80) return {};
    return DeckSessionVrrHostPacing{fresh.toBool(), state.toString()};
}
std::optional<DeckSessionVrr> parseSessionVrr(const QJsonObject& o) {
    const auto schema = o.value(v1::session_vrr::schema);
    const auto generation = o.value(v1::session_vrr::session_generation);
    const auto requested = o.value(v1::session_vrr::requested);
    const auto requestedFrom = o.value(v1::session_vrr::requested_from);
    const auto permission = o.value(v1::session_vrr::host_permission);
    const auto effective = o.value(v1::session_vrr::effective);
    const auto mode = o.value(v1::session_vrr::pacing_mode);
    const auto capture = o.value(v1::session_vrr::capture_pacing);
    const auto fallback = o.value(v1::session_vrr::fallback_reason);
    const auto host = o.value(v1::session_vrr::host_pacing);
    const auto token = [](const QJsonValue& value) {
        if (!value.isString()) return false;
        const auto text = value.toString();
        return !text.isEmpty() && text.size() <= 80 && std::all_of(text.cbegin(), text.cend(), [](QChar c) {
            return (c >= QChar('a') && c <= QChar('z')) || (c >= QChar('0') && c <= QChar('9')) || c == QChar('_');
        });
    };
    const auto gen = generation.toDouble(-1);
    if (!schema.isDouble() || schema.toDouble() != 1 || !generation.isDouble() ||
        !std::isfinite(gen) || gen < 0 || gen > 9007199254740991.0 || std::floor(gen) != gen ||
        !token(requested) || !token(requestedFrom) || !permission.isBool() || !effective.isBool() ||
        !token(mode) || !token(capture) || (!fallback.isNull() && !token(fallback))) return {};
    DeckSessionVrr record;
    record.sessionGeneration = qint64(gen); record.requested = requested.toString(); record.requestedFrom = requestedFrom.toString();
    record.hostPermission = permission.toBool(); record.effective = effective.toBool();
    record.pacingMode = mode.toString(); record.capturePacing = capture.toString();
    if (!fallback.isNull()) record.fallbackReason = fallback.toString();
    if (!host.isUndefined()) {
        if (!host.isObject()) return {};
        record.hostPacing = parseSessionVrrHostPacing(host.toObject());
        if (!record.hostPacing) return {};
    }
    return record;
}
DeckSessionVrrReading readSessionVrr(const QJsonValue& value) {
    using Kind = DeckSessionVrrReading::Kind;
    if (value.isUndefined()) return {};
    if (value.isNull()) return {Kind::Null, {}};
    if (!value.isObject()) return {Kind::Malformed, {}};
    auto record = parseSessionVrr(value.toObject());
    return {record ? Kind::Present : Kind::Malformed, std::move(record)};
}

std::optional<DeckPolarisSessionStatus> parseSessionStatus(const std::string_view json) {
    const auto object = parseObject(json);
    if (!object) {
        return std::nullopt;
    }
    DeckPolarisSessionStatus status;
    status.vrr = readSessionVrr(object->value("vrr"));
    status.state = toStd(object->value(QStringLiteral("state")).toString(QStringLiteral("unknown")));
    status.streamingActive = object->value(QStringLiteral("streaming_active")).toBool(false);
    status.game = toStd(object->value(QStringLiteral("game")).toString());
    status.gameUuid = toStd(object->value(QStringLiteral("game_uuid")).toString());
    status.ownerDeviceName = toStd(object->value(QStringLiteral("owner_device_name")).toString());
    status.clientRole = toStd(object->value(QStringLiteral("client_role")).toString(QStringLiteral("none")).toLower());
    status.ownedByClient = object->value(QStringLiteral("owned_by_client")).toBool(false);
    status.viewerCount = object->value(QStringLiteral("viewer_count")).toInt(0);
    const auto controls = object->value("controls").toObject();
    const auto id = object->value("game_id");
    status.gameId = id.toInt(0);
    status.sessionToken = toStd(object->value("session_token").toString());
    status.shutdownRequested = object->value("shutdown_requested").toBool(true) || controls.value("shutdown_in_progress").toBool(true);
    status.stopAllowed = controls.value("stop_allowed").toBool(false);
    status.authorityValid = object->value("state").isString() && object->value("streaming_active").isBool() &&
        object->value("owned_by_client").isBool() && object->value("client_role").isString() &&
        object->value("shutdown_requested").isBool() && controls.value("shutdown_in_progress").isBool() &&
        controls.value("stop_allowed").isBool() && id.isDouble() && id.toDouble() == status.gameId &&
        object->value("game_uuid").isString() && status.gameUuid.size() <= 256 &&
        object->value("session_token").isString() && status.sessionToken.size() <= 256;
    return status;
}

DeckPolarisRequestTarget splitRequestTarget(const std::string_view pathWithQuery) {
    const auto mark = pathWithQuery.find('?');
    if (mark == std::string_view::npos) {
        return DeckPolarisRequestTarget{.path = std::string(pathWithQuery), .query = {}};
    }
    return DeckPolarisRequestTarget{
        .path = std::string(pathWithQuery.substr(0, mark)),
        .query = std::string(pathWithQuery.substr(mark + 1)),
    };
}

std::optional<int> parseServerInfoHttpsPort(const std::string_view xml) {
    constexpr std::string_view open = "<HttpsPort>";
    constexpr std::string_view close = "</HttpsPort>";
    const auto start = xml.find(open);
    if (start == std::string_view::npos) {
        return std::nullopt;
    }
    const auto valueStart = start + open.size();
    const auto end = xml.find(close, valueStart);
    if (end == std::string_view::npos || end == valueStart) {
        return std::nullopt;
    }
    const auto digits = xml.substr(valueStart, end - valueStart);
    int port = 0;
    for (const char c : digits) {
        if (c < '0' || c > '9') {
            return std::nullopt;
        }
        port = port * 10 + (c - '0');
        if (port > 65535) {
            return std::nullopt;
        }
    }
    return port > 0 ? std::optional<int>(port) : std::nullopt;
}

namespace {

std::string_view describeNetworkError(const QNetworkReply::NetworkError error) {
    // Fixed strings on purpose: Qt's errorString() embeds the host address.
    switch (error) {
    case QNetworkReply::ConnectionRefusedError:
        return "connection refused";
    case QNetworkReply::RemoteHostClosedError:
        return "connection closed by the host";
    case QNetworkReply::HostNotFoundError:
        return "host name did not resolve";
    case QNetworkReply::TimeoutError:
    case QNetworkReply::OperationCanceledError:
        return "no answer within the timeout";
    case QNetworkReply::SslHandshakeFailedError:
        return "TLS handshake failed";
    case QNetworkReply::NetworkSessionFailedError:
    case QNetworkReply::TemporaryNetworkFailureError:
        return "network unavailable";
    default:
        return "network error";
    }
}

} // namespace

DeckPolarisServerInfoProbe probeServerInfoHttpsPort(const std::string& address, const int httpPort, const std::chrono::milliseconds timeout) {
    DeckPolarisServerInfoProbe probe;
    if (address.empty() || httpPort <= 0) {
        return probe;
    }
    QUrl url;
    url.setScheme(QStringLiteral("http"));
    url.setHost(QString::fromStdString(address));
    url.setPort(httpPort);
    url.setPath(QStringLiteral("/serverinfo"));
    QNetworkRequest request(url);
    request.setTransferTimeout(static_cast<int>(timeout.count()));
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);

    QNetworkAccessManager manager;
    QNetworkReply* reply = manager.get(request);
    QEventLoop loop;
    QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
    loop.exec();
    const auto body = reply->readAll();
    const auto networkError = reply->error();
    reply->deleteLater();
    probe.timedOut = networkError == QNetworkReply::OperationCanceledError || networkError == QNetworkReply::TimeoutError;
    if (networkError != QNetworkReply::NoError) {
        return probe;
    }
    probe.httpsPort = parseServerInfoHttpsPort(std::string_view(body.constData(), static_cast<std::size_t>(body.size())));
    return probe;
}

std::optional<int> resolveHttpsPortFromServerInfo(const std::string& address, const int httpPort, const std::chrono::milliseconds timeout) {
    return probeServerInfoHttpsPort(address, httpPort, timeout).httpsPort;
}

struct DeckPolarisClient::Session {
    QSslCertificate clientCertificate;
    QSslKey clientKey;
    QSslCertificate pinnedServerCertificate;
    QNetworkAccessManager manager;

    [[nodiscard]] bool usable() const {
        return !clientCertificate.isNull() && !clientKey.isNull() && !pinnedServerCertificate.isNull();
    }
};

DeckPolarisClient::DeckPolarisClient(
    DeckPolarisEndpoint endpoint,
    DeckPolarisTlsIdentity identity,
    const std::chrono::milliseconds timeout)
    : endpoint_(std::move(endpoint))
    , identity_(std::move(identity))
    , timeout_(timeout)
    , session_(std::make_shared<Session>()) {
    session_->clientCertificate = QSslCertificate(QByteArray::fromStdString(identity_.clientCertificatePem), QSsl::Pem);
    session_->clientKey = QSslKey(QByteArray::fromStdString(identity_.clientPrivateKeyPem), QSsl::Rsa, QSsl::Pem);
    session_->pinnedServerCertificate = QSslCertificate(QByteArray::fromStdString(identity_.pinnedServerCertificatePem), QSsl::Pem);
}

namespace {
class OneShotPostBody final : public QIODevice {
public:
    explicit OneShotPostBody(std::string body) : body_(std::move(body)) { open(QIODevice::ReadOnly | QIODevice::Unbuffered); }
    bool isSequential() const override { return true; }
    bool reset() override { return false; }
    bool seek(qint64) override { return false; }
    qint64 bytesAvailable() const override { return static_cast<qint64>(body_.size()) - offset_ + QIODevice::bytesAvailable(); }
protected:
    qint64 readData(char* data, qint64 length) override {
        const qint64 count = std::min(length, static_cast<qint64>(body_.size()) - offset_);
        if (!count) return -1;
        std::copy_n(body_.data() + offset_, count, data);
        offset_ += count;
        return count;
    }
    qint64 writeData(const char*, qint64) override { return -1; }
private:
    qint64 offset_ = 0;
    std::string body_;
};
}

namespace {
// Session-changing GameStream requests (/launch, /resume, /cancel) are GETs on
// the wire, and QNetworkAccessManager can transparently resend a GET it has
// already delivered (see docs/launch-deadlines.md). These go out exactly once
// over an owned socket instead, and their reply is read by this bounded
// HTTP/1.1 reader. Anything it cannot frame completely is "no receipt".
bool isSessionChangingGet(std::string_view path) {
    return path == "/launch" || path == "/resume" || path == "/cancel";
}

class SessionReplyReader {
public:
    explicit SessionReplyReader(std::size_t maxBody) : maxBody_(maxBody) {}

    void feed(const QByteArray& bytes) {
        if (done() || failed()) return;
        buffer_ += bytes;
        while (!done() && !failed() && step()) {}
        // A line can never legitimately need more than one line limit of input.
        if (!done() && !failed() && state_ != State::Body && state_ != State::ChunkData &&
            buffer_.size() > static_cast<qsizetype>(kMaxLine))
            fail("an over-long reply line");
    }

    // The peer ended the connection cleanly: only a close-delimited body may end here.
    void finishAtEof() {
        if (done() || failed()) return;
        if (state_ == State::Body && closeDelimited_) { state_ = State::Done; return; }
        fail("the connection ended before a complete reply");
    }

    [[nodiscard]] bool done() const { return state_ == State::Done; }
    [[nodiscard]] bool failed() const { return state_ == State::Failed; }
    [[nodiscard]] bool tooLarge() const { return tooLarge_; }
    [[nodiscard]] bool closeDelimited() const { return closeDelimited_; }
    [[nodiscard]] int status() const { return status_; }
    [[nodiscard]] const QByteArray& body() const { return body_; }
    [[nodiscard]] const std::string& failure() const { return failure_; }

private:
    enum class State { Status, Headers, Body, ChunkSize, ChunkData, ChunkEnd, Trailers, Done, Failed };
    static constexpr std::size_t kMaxLine = 8 * 1024;
    static constexpr std::size_t kMaxHeaderBytes = 32 * 1024; // all header, interim and trailer lines
    static constexpr int kMaxHeaderLines = 100;
    static constexpr int kMaxInterimReplies = 4;
    static constexpr std::size_t kMaxChunkFraming = 64 * 1024;

    void fail(std::string why) { state_ = State::Failed; failure_ = std::move(why); }

    // One CRLF-terminated line. A bare LF or CR is malformed, never guessed at.
    std::optional<QByteArray> line() {
        const auto end = buffer_.indexOf('\n');
        if (end < 0) return std::nullopt;
        if (end == 0 || buffer_.at(end - 1) != '\r') { fail("a reply line without CRLF"); return std::nullopt; }
        if (static_cast<std::size_t>(end) + 1 > kMaxLine) { fail("an over-long reply line"); return std::nullopt; }
        QByteArray text = buffer_.left(end - 1);
        buffer_.remove(0, end + 1);
        if (text.contains('\r') || text.contains('\0')) { fail("a control character in a reply line"); return std::nullopt; }
        // Chunk-size lines count against chunk framing; status, header, interim and
        // trailer lines against the header budget. Each bound holds on its own.
        (state_ == State::ChunkSize ? chunkFraming_ : headerBytes_) += static_cast<std::size_t>(end + 1);
        if (headerBytes_ > kMaxHeaderBytes) { fail("too many reply header bytes"); return std::nullopt; }
        if (chunkFraming_ > kMaxChunkFraming) { fail("too much chunk framing"); return std::nullopt; }
        return text;
    }

    static bool token(const QByteArray& name) {
        if (name.isEmpty()) return false;
        for (const char c : name) {
            const bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
                std::string_view("!#$%&'*+-.^_`|~").find(c) != std::string_view::npos;
            if (!ok) return false;
        }
        return true;
    }

    bool step() {
        switch (state_) {
        case State::Status: {
            const auto text = line();
            if (!text) return false;
            // HTTP/1.x SP 3DIGIT [SP reason]
            if (!(text->startsWith("HTTP/1.1 ") || text->startsWith("HTTP/1.0 ")) || text->size() < 12 ||
                (text->size() > 12 && text->at(12) != ' ')) { fail("a malformed status line"); return false; }
            int code = 0;
            for (int i = 9; i < 12; ++i) {
                const char c = text->at(i);
                if (c < '0' || c > '9') { fail("a malformed status code"); return false; }
                code = code * 10 + (c - '0');
            }
            if (code < 100 || code > 599) { fail("an out-of-range status code"); return false; }
            status_ = code;
            headers_.clear();
            headerLines_ = 0;
            state_ = State::Headers;
            return true;
        }
        case State::Headers: {
            const auto text = line();
            if (!text) return false;
            if (!text->isEmpty()) return header(*text);
            return endOfHeaders();
        }
        case State::Body: {
            if (buffer_.isEmpty()) return false;
            const auto room = static_cast<qsizetype>(maxBody_) - body_.size();
            const auto want = closeDelimited_ ? buffer_.size() : std::min<qsizetype>(buffer_.size(), remaining_);
            if (want > room) { tooLarge_ = true; fail("the host response exceeded the size limit"); return false; }
            body_ += buffer_.left(want);
            buffer_.remove(0, want);
            if (!closeDelimited_) {
                remaining_ -= want;
                if (remaining_ == 0) { state_ = State::Done; buffer_.clear(); }
            }
            return true;
        }
        case State::ChunkSize: {
            const auto text = line();
            if (!text) return false;
            auto size = text->left(text->indexOf(';') < 0 ? text->size() : text->indexOf(';')).trimmed();
            if (size.isEmpty() || size.size() > 15) { fail("a malformed chunk size"); return false; }
            qint64 value = 0;
            for (const char c : size) {
                const int digit = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
                if (digit < 0) { fail("a malformed chunk size"); return false; }
                value = value * 16 + digit;
            }
            if (value == 0) { state_ = State::Trailers; return true; }
            if (value > static_cast<qint64>(maxBody_) - body_.size()) { tooLarge_ = true; fail("the host response exceeded the size limit"); return false; }
            remaining_ = value;
            state_ = State::ChunkData;
            return true;
        }
        case State::ChunkData: {
            if (buffer_.isEmpty()) return false;
            const auto want = std::min<qsizetype>(buffer_.size(), remaining_);
            body_ += buffer_.left(want);
            buffer_.remove(0, want);
            remaining_ -= want;
            if (remaining_ == 0) state_ = State::ChunkEnd;
            return true;
        }
        case State::ChunkEnd: {
            if (buffer_.size() < 2) return false;
            if (buffer_.at(0) != '\r' || buffer_.at(1) != '\n') { fail("a chunk without its CRLF"); return false; }
            buffer_.remove(0, 2);
            chunkFraming_ += 2;
            state_ = State::ChunkSize;
            return true;
        }
        case State::Trailers: {
            const auto text = line();
            if (!text) return false;
            if (text->isEmpty()) { state_ = State::Done; buffer_.clear(); return true; }
            if (++headerLines_ > kMaxHeaderLines || text->startsWith(' ') || text->startsWith('\t') || text->indexOf(':') <= 0) {
                fail("a malformed trailer");
                return false;
            }
            return true;
        }
        case State::Done:
        case State::Failed:
            return false;
        }
        return false;
    }

    bool header(const QByteArray& text) {
        if (++headerLines_ > kMaxHeaderLines) { fail("too many reply headers"); return false; }
        if (text.startsWith(' ') || text.startsWith('\t')) { fail("a folded reply header"); return false; }
        const auto colon = text.indexOf(':');
        const auto name = colon > 0 ? text.left(colon) : QByteArray{};
        if (!token(name)) { fail("a malformed reply header"); return false; }
        headers_.emplace_back(name.toLower(), text.mid(colon + 1).trimmed());
        return true;
    }

    bool endOfHeaders() {
        if (status_ < 200) {
            // Interim replies carry no receipt; a protocol switch is never accepted here.
            if (status_ == 101 || ++interim_ > kMaxInterimReplies) { fail("an unsupported interim reply"); return false; }
            state_ = State::Status;
            return true;
        }
        std::optional<qint64> length;
        bool chunked = false;
        for (const auto& [name, value] : headers_) {
            if (name == "content-length") {
                if (value.isEmpty() || value.size() > 15) { fail("a malformed Content-Length"); return false; }
                qint64 parsed = 0;
                for (const char c : value) {
                    if (c < '0' || c > '9') { fail("a malformed Content-Length"); return false; }
                    parsed = parsed * 10 + (c - '0');
                }
                if (length && *length != parsed) { fail("conflicting Content-Length headers"); return false; }
                length = parsed;
            } else if (name == "transfer-encoding") {
                if (chunked || value.toLower() != "chunked") { fail("an unsupported Transfer-Encoding"); return false; }
                chunked = true;
            } else if (name == "content-encoding" && value.toLower() != "identity") {
                fail("an unsupported Content-Encoding");
                return false;
            }
        }
        if (chunked && length) { fail("both Transfer-Encoding and Content-Length"); return false; }
        if (status_ == 204 || status_ == 304) { state_ = State::Done; buffer_.clear(); return true; }
        if (chunked) { state_ = State::ChunkSize; return true; }
        if (length) {
            if (*length > static_cast<qint64>(maxBody_)) { tooLarge_ = true; fail("the host response exceeded the size limit"); return false; }
            remaining_ = *length;
            state_ = remaining_ == 0 ? State::Done : State::Body;
            if (remaining_ == 0) buffer_.clear();
            return true;
        }
        closeDelimited_ = true;
        state_ = State::Body;
        return true;
    }

    std::size_t maxBody_;
    State state_ = State::Status;
    QByteArray buffer_;
    QByteArray body_;
    std::vector<std::pair<QByteArray, QByteArray>> headers_;
    int status_ = 0;
    int headerLines_ = 0;
    int interim_ = 0;
    qint64 remaining_ = 0;
    bool closeDelimited_ = false;
    bool tooLarge_ = false;
    std::size_t headerBytes_ = 0;
    std::size_t chunkFraming_ = 0;
    std::string failure_;
};

struct SessionGetIdentity {
    QSslCertificate clientCertificate;
    QSslKey clientKey;
    QSslCertificate pinnedServerCertificate;
};

DeckPolarisResult<std::string> sendSessionGetOnce(const DeckPolarisEndpoint& endpoint, const DeckPolarisRequestTarget& target,
    const SessionGetIdentity& identity, std::size_t maxBodyBytes, std::chrono::milliseconds timeout,
    const std::function<bool()>& cancelled) {
    DeckPolarisResult<std::string> result;
    QUrl url;
    url.setScheme(QStringLiteral("https"));
    url.setHost(QString::fromStdString(endpoint.address));
    url.setPort(endpoint.httpsPort);
    url.setPath(QString::fromStdString(target.path));
    if (!target.query.empty()) url.setQuery(QString::fromStdString(target.query));
    // The same request target QNetworkAccessManager would put on the wire.
    QByteArray uri = url.toEncoded(QUrl::RemoveScheme | QUrl::RemoveAuthority | QUrl::RemoveFragment);
    QByteArray host = url.host(QUrl::FullyEncoded).toUtf8();
    const bool invalid = !url.isValid() || host.isEmpty() || !uri.startsWith('/') ||
        std::any_of(uri.begin(), uri.end(), [](char c) { return static_cast<unsigned char>(c) <= 0x20 || c == 0x7f; });
    if (invalid) {
        result.status = DeckPolarisRequestStatus::Unreachable;
        result.detail = "invalid request target";
        return result;
    }
    if (host.contains(':')) host = '[' + host + ']';
    if (endpoint.httpsPort != 443) host += ':' + QByteArray::number(endpoint.httpsPort);
    const QByteArray requestBytes = "GET " + uri + " HTTP/1.1\r\nHost: " + host +
        "\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
    if (cancelled && cancelled()) { result.status = DeckPolarisRequestStatus::Timeout; return result; }

    const QSslCertificate& pinned = identity.pinnedServerCertificate;
    QSslConfiguration ssl = QSslConfiguration::defaultConfiguration();
    ssl.setLocalCertificate(identity.clientCertificate);
    ssl.setPrivateKey(identity.clientKey);
    ssl.setCaCertificates({pinned});
    ssl.setPeerVerifyMode(QSslSocket::VerifyPeer);
    ssl.setAllowedNextProtocols({QByteArrayLiteral("http/1.1")});
    QSslSocket socket;
    socket.setSslConfiguration(ssl);
    socket.setReadBufferSize(64 * 1024);

    SessionReplyReader reply(maxBodyBytes);
    QEventLoop loop;
    QTimer deadline;
    QTimer cancellation;
    bool finished = false, stopping = false, sent = false, foreign = false, timedOut = false, cancelledNow = false;
    QAbstractSocket::SocketError socketError = QAbstractSocket::UnknownSocketError;
    const auto finish = [&] {
        if (finished) return;
        finished = true;
        loop.quit();
    };
    // Every abort this function starts is a refusal, never an end of reply.
    const auto stop = [&] {
        stopping = true;
        socket.abort();
        finish();
    };
    const auto drain = [&] {
        while (socket.bytesAvailable() > 0 && !reply.done() && !reply.failed())
            reply.feed(socket.read(64 * 1024));
    };
    QObject::connect(&socket, &QSslSocket::sslErrors, &socket, [&](const QList<QSslError>& errors) {
        // Only the expected self-signed/name errors, and only on the exact pinned certificate.
        QList<QSslError> tolerated;
        for (const auto& error : errors) {
            const bool expected = error.error() == QSslError::HostNameMismatch || error.error() == QSslError::SelfSignedCertificate ||
                error.error() == QSslError::CertificateUntrusted;
            if (expected && sameCertificate(error.certificate(), pinned)) tolerated.push_back(error);
            else foreign = true;
        }
        if (!foreign && tolerated.size() == errors.size()) socket.ignoreSslErrors(tolerated);
        else stop();
    });
    QObject::connect(&socket, &QSslSocket::encrypted, &socket, [&] {
        if (!sameCertificate(socket.peerCertificate(), pinned)) { foreign = true; stop(); return; }
        if (cancelled && cancelled()) { cancelledNow = true; stop(); return; }
        if (sent) return;
        sent = true;
        socket.write(requestBytes);
    });
    QObject::connect(&socket, &QSslSocket::readyRead, &socket, [&] {
        if (stopping) return;
        // Bytes before the request was written cannot be its reply: refuse before sending.
        if (!sent) { stop(); return; }
        drain();
        if (reply.done() || reply.failed()) stop();
    });
    const auto ended = [&] {
        if (stopping || finished) return;
        if (sent) {
            drain();
            reply.finishAtEof();
        }
        finish();
    };
    QObject::connect(&socket, &QSslSocket::disconnected, &socket, ended);
    QObject::connect(&socket, &QSslSocket::errorOccurred, &socket, [&](QAbstractSocket::SocketError error) {
        if (stopping || finished) return;
        if (error == QAbstractSocket::RemoteHostClosedError) { ended(); return; }
        socketError = error;
        finish();
    });
    deadline.setSingleShot(true);
    QObject::connect(&deadline, &QTimer::timeout, &socket, [&] { timedOut = true; stop(); });
    if (cancelled) {
        QObject::connect(&cancellation, &QTimer::timeout, &socket, [&] {
            if (cancelled()) { cancelledNow = true; stop(); }
        });
        cancellation.start(20);
    }
    deadline.start(timeout);
    socket.connectToHostEncrypted(QString::fromStdString(endpoint.address), static_cast<quint16>(endpoint.httpsPort));
    if (!finished) loop.exec();
    const auto peer = socket.peerCertificate();
    QObject::disconnect(&socket, nullptr, nullptr, nullptr);
    QObject::disconnect(&deadline, nullptr, nullptr, nullptr);
    QObject::disconnect(&cancellation, nullptr, nullptr, nullptr);
    deadline.stop();
    cancellation.stop();
    socket.abort();

    if (foreign || (!peer.isNull() && !sameCertificate(peer, pinned))) {
        result.status = DeckPolarisRequestStatus::CertMismatch;
        result.detail = "the host presented a certificate that is not the one pinned at pairing";
        return result;
    }
    if (timedOut || cancelledNow) {
        result.status = DeckPolarisRequestStatus::Timeout;
        result.detail = "no answer within the timeout";
        return result;
    }
    if (!sent) {
        result.status = DeckPolarisRequestStatus::Unreachable;
        result.detail = socketError == QAbstractSocket::ConnectionRefusedError ? "connection refused"
            : socketError == QAbstractSocket::HostNotFoundError ? "host name did not resolve"
            : socketError == QAbstractSocket::SslHandshakeFailedError ? "TLS handshake failed" : "network error";
        return result;
    }
    if (!reply.done()) {
        // Delivered, and no complete receipt: the host's outcome is unknown.
        result.status = DeckPolarisRequestStatus::Unreachable;
        result.detail = reply.failed() ? "no complete reply: " + reply.failure() : "connection closed by the host";
        return result;
    }
    if (reply.closeDelimited() && reply.status() >= 200 && reply.status() < 300) {
        // A TCP close without TLS close_notify ends the body exactly as a clean
        // close does through QSslSocket, so a close-delimited success can never
        // prove it is complete. A receipt needs Content-Length or chunking.
        result.status = DeckPolarisRequestStatus::Unreachable;
        result.detail = "no complete reply: a success without a length cannot prove it is complete";
        return result;
    }
    result.httpStatus = reply.status();
    if (result.httpStatus == 401 || result.httpStatus == 403) {
        result.status = DeckPolarisRequestStatus::Unauthorized;
        result.detail = "the host does not accept this client certificate";
        return result;
    }
    if (result.httpStatus < 200 || result.httpStatus >= 300) {
        result.status = DeckPolarisRequestStatus::HttpError;
        result.detail = "HTTP " + std::to_string(result.httpStatus);
        return result;
    }
    result.status = DeckPolarisRequestStatus::Ok;
    result.value = std::string(reply.body().constData(), static_cast<std::size_t>(reply.body().size()));
    return result;
}
} // namespace

DeckPolarisResult<std::string> DeckPolarisClient::get(const std::string& path, std::size_t maxBodyBytes,
    std::optional<std::chrono::milliseconds> timeout, const std::function<bool()>& cancelled) const {
    return request(path, maxBodyBytes, false, cancelled, "{}", false, timeout);
}

DeckPolarisResult<std::string> DeckPolarisClient::request(const std::string& path,
    std::size_t maxBodyBytes, bool post, const std::function<bool()>& cancelled, std::string postBody, bool remove,
    std::optional<std::chrono::milliseconds> timeout) const {
    const auto requestTimeout = timeout.value_or(timeout_);
    DeckPolarisResult<std::string> result;
    if (maxBodyBytes == 0 || maxBodyBytes > 4 * 1024 * 1024) {
        result.status = DeckPolarisRequestStatus::MalformedBody;
        result.detail = "invalid response size limit";
        return result;
    }
    if (!session_->usable() || endpoint_.address.empty()) {
        result.status = DeckPolarisRequestStatus::InvalidIdentity;
        result.detail = "client certificate, private key, pinned server certificate and address are all required";
        return result;
    }

    const auto target = splitRequestTarget(path);
    if (!post && isSessionChangingGet(target.path)) {
        return sendSessionGetOnce(endpoint_, target,
            {session_->clientCertificate, session_->clientKey, session_->pinnedServerCertificate},
            maxBodyBytes, requestTimeout, cancelled);
    }
    QUrl url;
    url.setScheme(QStringLiteral("https"));
    url.setHost(QString::fromStdString(endpoint_.address));
    url.setPort(endpoint_.httpsPort);
    url.setPath(QString::fromStdString(target.path));
    if (!target.query.empty()) {
        url.setQuery(QString::fromStdString(target.query));
    }

    QNetworkRequest request(url);
    // The pinned certificate is the only trust anchor. Polaris serves a
    // self-signed certificate under a name that never matches the address,
    // so the two errors that certificate legitimately raises are ignored for
    // that certificate alone; any other certificate fails the handshake and
    // the request never leaves this client.
    QSslConfiguration ssl = QSslConfiguration::defaultConfiguration();
    ssl.setLocalCertificate(session_->clientCertificate);
    ssl.setPrivateKey(session_->clientKey);
    ssl.setCaCertificates({session_->pinnedServerCertificate});
    ssl.setPeerVerifyMode(QSslSocket::VerifyPeer);
    request.setSslConfiguration(ssl);
    request.setTransferTimeout(static_cast<int>(requestTimeout.count()));
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);

    const QSslCertificate pinned = session_->pinnedServerCertificate;
    bool foreignCertificateSeen = false;
    // A new manager forces a new pin check before a mutation can leave.
    // HTTP/1.1 + an unbuffered, non-resettable upload prevents Qt's automatic
    // resend path from replaying a POST (QHttpNetworkConnectionChannel::resetUploadData).
    const auto uploadSize = static_cast<qint64>(postBody.size());
    OneShotPostBody upload(std::move(postBody));
    QNetworkAccessManager singleRequestManager;
    if (post) {
        request.setAttribute(QNetworkRequest::Http2AllowedAttribute, false);
        request.setAttribute(QNetworkRequest::DoNotBufferUploadDataAttribute, true);
        request.setAttribute(QNetworkRequest::AuthenticationReuseAttribute, QNetworkRequest::Manual);
        request.setRawHeader("Connection", "close");
        request.setHeader(QNetworkRequest::ContentTypeHeader, "application/json");
        request.setHeader(QNetworkRequest::ContentLengthHeader, uploadSize);
    }
    if (cancelled && cancelled()) { result.status = DeckPolarisRequestStatus::Timeout; return result; }
    QNetworkReply* reply = post ? (remove ? singleRequestManager.sendCustomRequest(request, "DELETE", &upload)
        : singleRequestManager.post(request, &upload)) : session_->manager.get(request);
    reply->setReadBufferSize(static_cast<qint64>(maxBodyBytes + 1));
    QByteArray body;
    bool tooLarge = false;
    const auto consume = [&] {
        if (!reply->isOpen()) return;
        body += reply->read(static_cast<qint64>(maxBodyBytes + 1) - body.size());
        if (body.size() > static_cast<qsizetype>(maxBodyBytes)) { tooLarge = true; reply->abort(); }
    };
    QObject::connect(reply, &QNetworkReply::readyRead, reply, consume);
    QObject::connect(reply, &QNetworkReply::encrypted, reply, [reply, pinned, &foreignCertificateSeen, cancelled] {
        if (cancelled && cancelled()) { reply->abort(); return; }
        // A chain trusted by the pinned certificate is not the exact pinned
        // peer. Reject it before Qt sends any HTTP request on a new connection.
        if (!sameCertificate(reply->sslConfiguration().peerCertificate(), pinned)) {
            foreignCertificateSeen = true;
            reply->abort();
        }
    });
    QObject::connect(reply, &QNetworkReply::sslErrors, reply, [reply, pinned, &foreignCertificateSeen](const QList<QSslError>& errors) {
        QList<QSslError> tolerated;
        for (const auto& error : errors) {
            const bool onPinned = sameCertificate(error.certificate(), pinned);
            const bool expectedForSelfSigned = error.error() == QSslError::HostNameMismatch
                || error.error() == QSslError::SelfSignedCertificate
                || error.error() == QSslError::CertificateUntrusted;
            if (onPinned && expectedForSelfSigned) {
                tolerated.push_back(error);
            } else {
                foreignCertificateSeen = true;
            }
        }
        if (!foreignCertificateSeen && tolerated.size() == errors.size()) {
            reply->ignoreSslErrors(tolerated);
        }
    });
    QEventLoop loop;
    QTimer deadline;
    deadline.setSingleShot(true);
    QObject::connect(&deadline, &QTimer::timeout, reply, &QNetworkReply::abort);
    QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
    QTimer cancellation;
    if (cancelled) {
        QObject::connect(&cancellation, &QTimer::timeout, reply, [reply, cancelled] { if (cancelled()) reply->abort(); });
        cancellation.start(20);
    }
    deadline.start(requestTimeout);
    if (!reply->isFinished()) loop.exec();
    consume();

    const auto peer = reply->sslConfiguration().peerCertificate();
    const auto networkError = reply->error();
    result.httpStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    reply->deleteLater();

    if (foreignCertificateSeen || (!peer.isNull() && !sameCertificate(peer, pinned))) {
        result.status = DeckPolarisRequestStatus::CertMismatch;
        result.detail = "the host presented a certificate that is not the one pinned at pairing";
        return result;
    }
    if (tooLarge) {
        result.status = DeckPolarisRequestStatus::MalformedBody;
        result.detail = "the host response exceeded the size limit";
        return result;
    }
    if (networkError == QNetworkReply::OperationCanceledError || networkError == QNetworkReply::TimeoutError) {
        result.status = DeckPolarisRequestStatus::Timeout;
        result.detail = "no answer within the timeout";
        return result;
    }
    if (peer.isNull()) {
        result.status = DeckPolarisRequestStatus::Unreachable;
        result.detail = std::string(describeNetworkError(networkError));
        return result;
    }
    if (result.httpStatus == 0 || (result.httpStatus >= 200 && result.httpStatus < 300
                                  && networkError != QNetworkReply::NoError)) {
        result.status = DeckPolarisRequestStatus::Unreachable;
        result.detail = std::string(describeNetworkError(networkError));
        return result;
    }
    // Preserve only authenticated, bounded bodies for the host's refusal copy.
    if ((post || path == "/polaris/v1/host/steam") && result.httpStatus >= 200 && result.httpStatus < 600)
        result.value = std::string(body.constData(), static_cast<std::size_t>(body.size()));
    if (result.httpStatus == 401 || result.httpStatus == 403) {
        result.status = DeckPolarisRequestStatus::Unauthorized;
        result.detail = "the host does not accept this client certificate";
        return result;
    }
    if (networkError != QNetworkReply::NoError || result.httpStatus < 200 || result.httpStatus >= 300) {
        result.status = DeckPolarisRequestStatus::HttpError;
        result.detail = result.httpStatus > 0 ? "HTTP " + std::to_string(result.httpStatus) : std::string(describeNetworkError(networkError));
        return result;
    }
    result.status = DeckPolarisRequestStatus::Ok;
    result.value = std::string(body.constData(), static_cast<std::size_t>(body.size()));
    return result;
}

DeckPolarisResult<bool> DeckPolarisClient::watchSessionEvents(int advertisedPort,
    const std::function<void()>& refresh, const std::function<bool()>& cancelled,
    std::chrono::milliseconds idleTimeout) const {
    DeckPolarisResult<bool> result;
    if (!session_->usable() || endpoint_.address.empty() || advertisedPort < 1 || advertisedPort > 65535) {
        result.status = DeckPolarisRequestStatus::InvalidIdentity; return result;
    }
    if (cancelled && cancelled()) { result.status = DeckPolarisRequestStatus::Timeout; return result; }
    QUrl url;
    url.setScheme("https"); url.setHost(QString::fromStdString(endpoint_.address));
    url.setPort(advertisedPort); url.setPath("/api/polaris/events");
    QNetworkRequest request(url);
    QSslConfiguration ssl = QSslConfiguration::defaultConfiguration();
    ssl.setLocalCertificate(session_->clientCertificate); ssl.setPrivateKey(session_->clientKey);
    ssl.setCaCertificates({session_->pinnedServerCertificate}); ssl.setPeerVerifyMode(QSslSocket::VerifyPeer);
    request.setSslConfiguration(ssl);
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    request.setAttribute(QNetworkRequest::Http2AllowedAttribute, false);
    request.setAttribute(QNetworkRequest::AuthenticationReuseAttribute, QNetworkRequest::Manual);
    request.setRawHeader("Accept", "text/event-stream");
    request.setRawHeader("Cache-Control", "no-cache");
    QNetworkAccessManager manager; // A new exact-pin admission on every connection.
    auto* reply = manager.get(request);
    reply->setReadBufferSize(65536);
    const auto pinned = session_->pinnedServerCertificate;
    bool foreign = false, admitted = false, headers = false, malformed = false, rejected = false;
    QEventLoop loop;
    QTimer deadline, cancellation;
    deadline.setSingleShot(true);
    const int idleMs = static_cast<int>(std::clamp<qint64>(idleTimeout.count(), 20, 30000));
    DeckSessionEventParser parser([&] { if (refresh && !(cancelled && cancelled())) refresh(); });
    QObject::connect(reply, &QNetworkReply::encrypted, reply, [&] {
        if (cancelled && cancelled()) { reply->abort(); return; }
        if (!sameCertificate(reply->sslConfiguration().peerCertificate(), pinned)) {
            foreign = true; reply->abort(); return;
        }
        admitted = true;
    });
    QObject::connect(reply, &QNetworkReply::sslErrors, reply, [&](const QList<QSslError>& errors) {
        QList<QSslError> tolerated;
        for (const auto& error : errors) {
            const bool expected = error.error() == QSslError::HostNameMismatch ||
                error.error() == QSslError::SelfSignedCertificate || error.error() == QSslError::CertificateUntrusted;
            if (sameCertificate(error.certificate(), pinned) && expected) tolerated.push_back(error);
            else foreign = true;
        }
        if (!foreign && tolerated.size() == errors.size()) reply->ignoreSslErrors(tolerated);
    });
    const auto admitHeaders = [&] {
        if (headers || rejected) return;
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        if (!status) return;
        if (status != 200) { rejected = true; reply->abort(); return; }
        const auto type = reply->rawHeader("Content-Type").split(';').first().trimmed().toLower();
        if (!admitted || type != "text/event-stream") { malformed = true; reply->abort(); return; }
        headers = true;
        deadline.start(idleMs);
        if (refresh && !(cancelled && cancelled())) refresh(); // Reconnect is a resync boundary.
    };
    QObject::connect(reply, &QNetworkReply::metaDataChanged, reply, admitHeaders);
    const auto consume = [&] {
        admitHeaders();
        if (!headers || !reply->isOpen() || malformed) return;
        // Bound work per delivery as well as parser storage. A host flooding
        // records cannot keep the cancellation timer from running indefinitely.
        int budget = 256 * 1024;
        while (reply->bytesAvailable() > 0) {
            if ((cancelled && cancelled()) || budget <= 0) {
                if (budget <= 0) malformed = true;
                reply->abort(); return;
            }
            const auto before = parser.records();
            const auto bytes = reply->read(std::min(4096, budget));
            if (bytes.isEmpty()) break;
            budget -= bytes.size();
            if (!parser.feed(bytes)) { malformed = true; reply->abort(); return; }
            // Incomplete dribbles do not keep a stalled stream alive.
            if (parser.records() != before) deadline.start(idleMs);
        }
    };
    QObject::connect(reply, &QNetworkReply::readyRead, reply, consume);
    QObject::connect(reply, &QNetworkReply::finished, &loop, &QEventLoop::quit);
    QObject::connect(&deadline, &QTimer::timeout, reply, &QNetworkReply::abort);
    QObject::connect(&cancellation, &QTimer::timeout, reply, [&] { if (cancelled && cancelled()) reply->abort(); });
    cancellation.start(20); deadline.start(timeout_);
    if (!reply->isFinished()) loop.exec();
    consume();
    result.httpStatus = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const auto error = reply->error();
    if (foreign) result.status = DeckPolarisRequestStatus::CertMismatch;
    else if (result.httpStatus == 401 || result.httpStatus == 403) result.status = DeckPolarisRequestStatus::Unauthorized;
    else if (rejected) result.status = DeckPolarisRequestStatus::HttpError;
    else if (malformed) result.status = DeckPolarisRequestStatus::MalformedBody;
    else if (error == QNetworkReply::OperationCanceledError || error == QNetworkReply::TimeoutError)
        result.status = DeckPolarisRequestStatus::Timeout;
    else if (!headers || !admitted) result.status = DeckPolarisRequestStatus::Unreachable;
    else if (error != QNetworkReply::NoError) result.status = DeckPolarisRequestStatus::HttpError;
    else if (!parser.complete()) result.status = DeckPolarisRequestStatus::MalformedBody;
    else { result.status = DeckPolarisRequestStatus::Ok; result.value = true; }
    // Destroy the reply while its parser/timers and captured locals still live.
    delete reply;
    return result;
}

namespace {

template <typename T, typename Parser>
DeckPolarisResult<T> parsed(DeckPolarisResult<std::string> raw, Parser&& parser) {
    DeckPolarisResult<T> result;
    result.status = raw.status;
    result.httpStatus = raw.httpStatus;
    result.detail = std::move(raw.detail);
    if (!raw.ok()) {
        return result;
    }
    auto value = parser(*raw.value);
    if (!value) {
        result.status = DeckPolarisRequestStatus::MalformedBody;
        result.detail = "the host answered with a body this client could not read";
        return result;
    }
    result.value = std::move(*value);
    return result;
}

} // namespace

DeckPolarisResult<DeckDoctorReceipt> DeckPolarisClient::runDoctorAction(const DeckDoctorRequest& action,
    const std::function<bool()>& cancelled) const {
    const auto body = doctorRequestBody(action);
    if (!body) return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const auto raw = request("/polaris/v1/doctor/action", 128 * 1024, true, cancelled,
        QJsonDocument(*body).toJson(QJsonDocument::Compact).toStdString());
    DeckPolarisResult<DeckDoctorReceipt> result{raw.status, raw.httpStatus, {}, {}};
    // A scoped rollback_unconfirmed is meaningful even though the host returns
    // HTTP 409. No redirect, generic error body or raw prose becomes a receipt.
    if (!raw.value || (raw.httpStatus != 200 && raw.httpStatus != 409)) return result;
    const auto object = parseObject(*raw.value);
    const auto receipt = object ? parseDoctorReceipt(*object, raw.httpStatus, action) : std::nullopt;
    if (!receipt) { result.status = DeckPolarisRequestStatus::MalformedBody; return result; }
    result.status = DeckPolarisRequestStatus::Ok; result.value = receipt; return result;
}

DeckPolarisResult<bool> DeckPolarisClient::setLiveTuningEnabled(bool enabled,
    const DeckLiveTuningTelemetry& observed, const std::function<bool()>& cancelled) const {
    // Validate the backend-only decision context again before serializing it.
    static const QRegularExpression revision("^[a-fA-F0-9]{64}$");
    if (observed.generation <= 0 || observed.generation > 9007199254740991LL || observed.appSession.trimmed().isEmpty() ||
        observed.appSession.size() > 256 || !revision.match(observed.revision).hasMatch())
        return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const QJsonObject body{{"enabled", enabled}, {"app_session_id", observed.appSession},
        {"session_generation", observed.generation}, {"configuration_revision", observed.revision}};
    auto raw = request("/polaris/v1/session/adaptive-bitrate", 128 * 1024, true, cancelled,
        QJsonDocument(body).toJson(QJsonDocument::Compact).toStdString());
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<bool>(std::move(raw), [](const std::string& json) -> std::optional<bool> {
        const auto object = parseObject(json);
        if (!object || !object->value("status").isBool()) return {};
        return object->value("status").toBool();
    });
}

DeckPolarisResult<bool> DeckPolarisClient::setFixedBitrate(int bitrateKbps,
    const DeckLiveTuningTelemetry& observed, const std::function<bool()>& cancelled) const {
    if (bitrateKbps < 1000 || bitrateKbps > 500000 || !observed.supported || observed.generation <= 0 ||
        observed.generation > 9007199254740991LL || observed.appSession.trimmed().isEmpty() || observed.appSession.size() > 256)
        return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    // This route has session-generation admission, not a revision CAS. The
    // observer checks the reviewed configuration immediately before dispatch.
    const QJsonObject body{{"bitrate_kbps", bitrateKbps}, {"app_session_id", observed.appSession},
        {"session_generation", observed.generation}};
    auto raw = request("/polaris/v1/session/bitrate", 128 * 1024, true, cancelled,
        QJsonDocument(body).toJson(QJsonDocument::Compact).toStdString());
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<bool>(std::move(raw), [](const std::string& json) -> std::optional<bool> {
        const auto object = parseObject(json);
        if (!object || !object->value("status").isBool()) return {};
        // The receipt's bitrate_kbps is a controller target, not encoder proof.
        return object->value("status").toBool();
    });
}

DeckPolarisResult<QVariantMap> DeckPolarisClient::fetchPyrowaveAdvice(int width, int height, int fps, const std::function<bool()>& cancelled) const {
    if (width < 1 || width > 16384 || height < 1 || height > 16384 || fps < 1 || fps > 1000 || (cancelled && cancelled())) return {};
    const auto caps = fetchCapabilities();
    if (!caps.ok() || (cancelled && cancelled()) || !caps.value->pyrowaveAdvice) return {};
    // Match the supported pyrowave-186f0393-sdr420-v1 native profile.
    const auto path=QString("/polaris/v1/pyrowave/advice?width=%1&height=%2&fps=%3&chroma=420").arg(width).arg(height).arg(fps);
    return parsed<QVariantMap>(request(path.toStdString(),32*1024,false,cancelled), [=](const std::string& json)->std::optional<QVariantMap> {
        const auto o=parseObject(json); const auto advice=o ? parsePyrowaveAdvice(*o) : std::nullopt;
        return advice && advice->matches(width,height,fps) ? std::optional<QVariantMap>(advice->toMap()) : std::nullopt;
    });
}
DeckPolarisResult<DeckDesktopSteam> DeckPolarisClient::fetchDesktopSteam() const {
    const auto raw = get("/polaris/v1/host/steam", 32 * 1024);
    DeckPolarisResult<DeckDesktopSteam> result {raw.status, raw.httpStatus, raw.detail, {}};
    if (raw.value) result.value = parseDesktopSteam(*raw.value);
    if (raw.ok() && !result.value) result.status = DeckPolarisRequestStatus::MalformedBody;
    return result;
}
DeckPolarisResult<DeckDesktopSteam> DeckPolarisClient::controlDesktopSteam(const std::string& action, const std::string& revision,
    bool confirm, const std::function<bool()>& cancelled) const {
    if ((action != "open" && action != "big_picture" && action != "quit") || revision.empty())
        return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const auto body = QJsonDocument(QJsonObject{{"action", QString::fromStdString(action)},
        {"revision", QString::fromStdString(revision)}, {"confirm_game_quit", confirm}}).toJson(QJsonDocument::Compact).toStdString();
    const auto raw = request("/polaris/v1/host/steam/action", 32 * 1024, true, cancelled, body);
    DeckPolarisResult<DeckDesktopSteam> result {raw.status, raw.httpStatus, raw.detail, {}};
    if (raw.value) result.value = parseDesktopSteam(*raw.value);
    if (raw.ok() && !result.value) result.status = DeckPolarisRequestStatus::MalformedBody;
    if (result.value && (!raw.ok() || raw.httpStatus != 200)) result.value->accepted = false;
    return result;
}

DeckPolarisResult<DeckHostPower> DeckPolarisClient::fetchHostPower() const {
    return parsed<DeckHostPower>(get("/polaris/v1/host/power", 32 * 1024), parseHostPower);
}

DeckPolarisResult<DeckHostSettings> DeckPolarisClient::fetchHostSettings(const std::function<bool()>& cancelled) const {
    return parsed<DeckHostSettings>(request("/polaris/v1/client-settings", 2 * 1024 * 1024, false, cancelled), parseHostSettings);
}
DeckPolarisResult<bool> DeckPolarisClient::fetchHostSettingsIdle(const std::function<bool()>& cancelled) const {
    return parsed<bool>(request("/polaris/v1/session/status", 2 * 1024 * 1024, false, cancelled), parseHostSettingsIdle);
}
DeckPolarisResult<DeckHostSettings> DeckPolarisClient::setHostResumeTimeout(int seconds,
    const std::function<bool()>& cancelled) const {
    if (seconds < 0 || seconds > 86400) return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const auto body = QJsonDocument(QJsonObject{{"disconnect_resume_timeout_seconds", seconds}}).toJson(QJsonDocument::Compact).toStdString();
    auto raw = request("/polaris/v1/client-settings", 2 * 1024 * 1024, true, cancelled, body);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckHostSettings>(std::move(raw), parseHostSettings);
}
DeckPolarisResult<DeckHostSettings> DeckPolarisClient::setHostProfile(const QString& display, int bitrate, bool clear,
    const std::function<bool()>& cancelled) const {
    if (clear ? (!display.isEmpty() || bitrate != 0) : !validHostProfile(display, bitrate))
        return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const auto values = clear ? QJsonObject{{"clear_display_mode", true}, {"clear_target_bitrate", true}}
                              : QJsonObject{{"display_mode", display}, {"target_bitrate_kbps", bitrate}};
    const auto body = QJsonDocument(values).toJson(QJsonDocument::Compact).toStdString();
    auto raw = request("/polaris/v1/client-settings", 2 * 1024 * 1024, true, cancelled, body);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckHostSettings>(std::move(raw), parseHostSettings);
}
DeckPolarisResult<DeckHostSettings> DeckPolarisClient::setSessionProfile(const QString& display, int bitrate, bool clear,
    const DeckLiveTuningTelemetry& observed, const std::function<bool()>& cancelled) const {
    if ((clear ? (!display.isEmpty() || bitrate != 0) : (!validHostProfile(display, bitrate) || !observed.supported)) ||
        observed.generation <= 0 || observed.generation > 9007199254740991LL ||
        observed.appSession.trimmed().isEmpty() || observed.appSession.size() > 256)
        return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    auto body = clear ? QJsonObject{{"clear_display_mode", true}, {"clear_target_bitrate", true}}
                      : QJsonObject{{"display_mode", display}, {"target_bitrate_kbps", bitrate}};
    body["app_session_id"] = observed.appSession;
    body["session_generation"] = observed.generation;
    auto raw = request("/polaris/v1/client-settings", 2 * 1024 * 1024, true, cancelled,
        QJsonDocument(body).toJson(QJsonDocument::Compact).toStdString());
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    // This receipt confirms only the durable profile. Encoder proof is separate.
    return parsed<DeckHostSettings>(std::move(raw), parseHostSettings);
}
DeckPolarisResult<DeckHostSettings> DeckPolarisClient::setHostDefaultMode(const QString& mode,
    const std::function<bool()>& cancelled) const {
    if (mode.isEmpty() || normalizeLaunchMode(mode.toStdString()) != mode.toStdString())
        return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const auto body = QJsonDocument(QJsonObject{{"stream_display_mode", mode}}).toJson(QJsonDocument::Compact).toStdString();
    auto raw = request("/polaris/v1/client-settings", 2 * 1024 * 1024, true, cancelled, body);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckHostSettings>(std::move(raw), parseHostSettings);
}

DeckPolarisResult<DeckHostSleepReceipt> DeckPolarisClient::requestHostSleep(const std::function<bool()>& cancelled) const {
    const auto raw = request("/polaris/v1/host/sleep", 32 * 1024, true, cancelled);
    DeckPolarisResult<DeckHostSleepReceipt> result{raw.status, raw.httpStatus, raw.detail, {}};
    if (!raw.value) return result;
    const auto object = parseObject(*raw.value);
    if (!object) { if (raw.ok()) result.status = DeckPolarisRequestStatus::MalformedBody; return result; }
    result.value = DeckHostSleepReceipt{raw.ok() && raw.httpStatus == 200 && object->value("status").toBool(false),
        object->value("code").toString().left(64).toStdString(),
        object->value("error").toString().simplified().left(400).toStdString()};
    return result;
}

DeckPolarisResult<DeckSpaces> DeckPolarisClient::fetchSpaces(const std::function<bool()>& cancelled) const {
    auto raw = request("/polaris/v1/spaces", 2 * 1024 * 1024, false, cancelled);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckSpaces>(std::move(raw), parseSpaces);
}
DeckPolarisResult<DeckSpaces> DeckPolarisClient::selectSpace(const std::string& id, const std::string& previous,
    const std::function<bool()>& cancelled) const {
    if ((id != "desktop" && !validSpaceId(id)) || (previous != "desktop" && !validSpaceId(previous)))
        return {DeckPolarisRequestStatus::MalformedBody, 0, "invalid destination", {}};
    const auto body = QJsonDocument(QJsonObject{{"space_id", QString::fromStdString(id)},
        {"previous_space_id", QString::fromStdString(previous)}}).toJson(QJsonDocument::Compact).toStdString();
    auto raw = request("/polaris/v1/spaces/select", 2 * 1024 * 1024, true, cancelled, body);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckSpaces>(std::move(raw), parseSpaces);
}
DeckPolarisResult<std::vector<DeckPolarisGame>> DeckPolarisClient::fetchSpaceLibrary(const std::string& id,
    const std::function<bool()>& cancelled) const {
    if (!validSpaceId(id)) return {DeckPolarisRequestStatus::MalformedBody, 0, "invalid Space", {}};
    auto raw = request("/polaris/v1/spaces/library?space_id=" + id, 2 * 1024 * 1024, false, cancelled);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<std::vector<DeckPolarisGame>>(std::move(raw), [&](const std::string& body) -> std::optional<std::vector<DeckPolarisGame>> {
        if (!uniqueJsonFields(body)) return {};
        const auto o = parseObject(body);
        if (!o || o->value(v1::space_library::schema) != QJsonValue(1) || o->value(v1::space_library::status) != QJsonValue(true) ||
            o->value(v1::space_library::space_id).toString().toStdString() != id) return {};
        auto page = parseGamesPage(body);
        if (!page || page->games.size() > 4097 || page->games.size() != static_cast<std::size_t>(o->value(v1::space_library::games).toArray().size())) return {};
        QSet<QString> ids;
        for (const auto& game : page->games) {
            const auto key = QString::fromStdString(game.id);
            if (game.spaceId != id || !spaceGameIdentity(game.id) || ids.contains(key)) return {};
            ids.insert(key);
        }
        return std::move(page->games);
    });
}

DeckPolarisResult<DeckPolarisCapabilities> DeckPolarisClient::fetchCapabilities() const {
    return parsed<DeckPolarisCapabilities>(get("/polaris/v1/capabilities"), [](const std::string& body) {
        return parseCapabilities(body);
    });
}

DeckPolarisResult<DeckPolarisGamesPage> DeckPolarisClient::fetchGamesPage(const int limit, const int offset, bool desktop) const {
    return parsed<DeckPolarisGamesPage>(
        get("/polaris/v1/games?limit=" + std::to_string(limit) + "&offset=" + std::to_string(offset) + (desktop ? "&environment=desktop" : "")),
        [](const std::string& body) {
            return parseGamesPage(body);
        });
}

DeckPolarisResult<std::vector<DeckPolarisGame>> DeckPolarisClient::fetchAllGames(const int pageSize,
    const std::function<bool()>& cancelled, bool desktop) const {
    DeckPolarisResult<std::vector<DeckPolarisGame>> result;
    std::vector<DeckPolarisGame> games;
    const int limit = pageSize > 0 ? pageSize : 100;
    constexpr int kMaxPages = 50;
    for (int page = 0; page < kMaxPages; ++page) {
        if (cancelled && cancelled()) { result.detail = "library read cancelled"; return result; }
        auto pageResult = fetchGamesPage(limit, static_cast<int>(games.size()), desktop);
        if (cancelled && cancelled()) { result.detail = "library read cancelled"; return result; }
        if (!pageResult.ok()) {
            result.status = pageResult.status;
            result.httpStatus = pageResult.httpStatus;
            result.detail = std::move(pageResult.detail);
            return result;
        }
        const auto fetched = pageResult.value->games.size();
        for (auto& game : pageResult.value->games) {
            games.push_back(std::move(game));
        }
        // Polaris reports `total` as the index it stopped at, which equals
        // offset + limit on a full page, so only a short page ends the walk.
        if (fetched < static_cast<std::size_t>(limit)) {
            break;
        }
    }
    result.status = DeckPolarisRequestStatus::Ok;
    result.value = std::move(games);
    return result;
}

DeckPolarisResult<DeckPolarisSessionStatus> DeckPolarisClient::fetchSessionStatus(const std::function<bool()>& cancelled) const {
    auto raw = request("/polaris/v1/session/status", 4 * 1024 * 1024, false, cancelled);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckPolarisSessionStatus>(std::move(raw), [](const std::string& body) {
        return parseSessionStatus(body);
    });
}

DeckPolarisResult<bool> DeckPolarisClient::stopSession(const std::string& token, const std::function<bool()>& cancelled) const {
    if (token.empty() || token.size() > 256) return {DeckPolarisRequestStatus::MalformedBody, 0, {}, {}};
    const auto body = QJsonDocument(QJsonObject{{"session_token", QString::fromStdString(token)}}).toJson(QJsonDocument::Compact).toStdString();
    const auto raw = request("/polaris/v1/session/stop", 32 * 1024, true, cancelled, body);
    DeckPolarisResult<bool> result{raw.status, raw.httpStatus, raw.detail, {}};
    if (!raw.ok() || raw.httpStatus != 200) return result;
    const auto object = parseObject(*raw.value);
    if (!object || object->value("status") != QJsonValue(true)) { result.status = DeckPolarisRequestStatus::MalformedBody; return result; }
    result.value = true;
    return result;
}

DeckPolarisResult<bool> DeckPolarisClient::uploadClientMedia(const DeckClientMediaSample& sample, const DeckClientMediaScope& scope,
    const std::function<bool()>& cancelled) const {
    const auto body = clientMediaBody(sample, scope);
    const auto stop = [&] { return (cancelled && cancelled()) || !freshClientMedia(sample, clientMediaMonotonicMs()); };
    if (!body || stop()) return {.status = DeckPolarisRequestStatus::MalformedBody};
    auto response = request("/polaris/v1/session/telemetry", 16384, true, stop, body->toStdString());
    if (response.ok() && response.httpStatus != 200) { response.status = DeckPolarisRequestStatus::HttpError; response.value.reset(); }
    return parsed<bool>(std::move(response), [](const std::string& raw) -> std::optional<bool> {
        const auto document = QJsonDocument::fromJson(QByteArray::fromStdString(raw));
        const auto value = document.object().value("status");
        if (!document.isObject() || !value.isBool()) return {};
        return value.toBool();
    });
}

DeckPolarisResult<DeckHostTelemetry> DeckPolarisClient::fetchHostTelemetry(const std::function<bool()>& cancelled) const {
    // The same finite budget as the other reads of this endpoint: Polaris repeats
    // its Doctor report, Live Tuning history included, in several sections.
    auto raw = request("/polaris/v1/session/status", 2 * 1024 * 1024, false, cancelled);
    if (raw.ok() && raw.httpStatus != 200) { raw.status = DeckPolarisRequestStatus::HttpError; raw.value.reset(); }
    return parsed<DeckHostTelemetry>(std::move(raw), parseHostTelemetry);
}

DeckPolarisResult<QVariantMap> DeckPolarisClient::gameTool(const QString& game, const QString& action,
    const QVariantMap& values, const std::function<bool()>& cancelled) const {
    const auto spec = gameToolRequest(game, action, values);
    if (!spec) return {DeckPolarisRequestStatus::MalformedBody, 0, "invalid game action", {}};
    const auto raw = request(spec->path, 2 * 1024 * 1024, spec->method != "GET", cancelled, spec->body, spec->method == "DELETE");
    if (!raw.ok()) return {raw.status, raw.httpStatus, "game action unavailable", {}};
    const auto parsed = gameToolReply(game, action, values, *raw.value);
    return {parsed ? DeckPolarisRequestStatus::Ok : DeckPolarisRequestStatus::MalformedBody,
        raw.httpStatus, "game action response", parsed};
}

} // namespace nova::deck::polaris
