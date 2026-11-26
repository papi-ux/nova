#include "runtime/deck_display_capabilities.h"
#include <cmath>
#include <QRegularExpression>
#include <limits>
#include "polaris/deck_stream_capabilities.h"

namespace nova::deck::runtime {

static QJsonObject devicePreview(const DeckDeviceInfo& device, const QString& output) {
    QJsonObject preview{{"device_class", device.deviceClass}, {"output", output}};
    if (!device.model.isEmpty()) preview["model"] = device.model;
    return preview;
}

QJsonObject deckDisplayPreview(const DeckDeviceInfo& device, const QString& connector, QSize screenSize, qreal pixelRatio) {
    // DRM and XRandR connector names distinguish the physical output. A compositor
    // can also expose an opaque virtual desktop which says nothing about the panel.
    static const QRegularExpression wired(R"(^(HDMI(-[AB])?|DP|DisplayPort|DVI(-[ADI])?|VGA)-?\d+(-\d+)*$)",
        QRegularExpression::CaseInsensitiveOption);
    static const QRegularExpression internal(R"(^(eDP|LVDS|DSI)-?\d+(-\d+)*$)", QRegularExpression::CaseInsensitiveOption);
    QString output = "unknown";
    if (wired.match(connector).hasMatch()) output = "external";
    else if (device.frameMode) output = "virtual_screen";
    else if (internal.match(connector).hasMatch()) output = device.deviceClass == "tv" ? "tv" : "builtin";
    auto preview = devicePreview(device, output);
    const auto width = screenSize.width() * pixelRatio, height = screenSize.height() * pixelRatio;
    if (output != "unknown" && screenSize.width() > 0 && screenSize.height() > 0 && pixelRatio > 0 &&
        width >= 1 && height >= 1 && width <= std::numeric_limits<int>::max() && height <= std::numeric_limits<int>::max()) {
        preview["width"] = qRound(width);
        preview["height"] = qRound(height);
    }
    return preview;
}

DeckDisplayCapabilities::DeckDisplayCapabilities(RefreshReader reader, QObject* parent)
    : QObject(parent), reader_(std::move(reader)) {
    if (!reader_) reader_ = [](QScreen* screen) { return screen->refreshRate(); };
    applyRate(0);
}

DeckDisplayCapabilities::~DeckDisplayCapabilities() { rateLimit_->store(60); }

void DeckDisplayCapabilities::watchWindow(QWindow* window) {
    for (const auto& connection : windowConnections_) disconnect(connection);
    windowConnections_.clear();
    window_ = window;
    if (window) {
        windowConnections_.push_back(connect(window, &QWindow::screenChanged, this, [this] { watchScreen(); }));
        windowConnections_.push_back(connect(window, &QObject::destroyed, this, [this] { watchWindow(nullptr); }));
    }
    watchScreen();
}

void DeckDisplayCapabilities::watchScreen() {
    for (const auto& connection : screenConnections_) disconnect(connection);
    screenConnections_.clear();
    screen_ = window_ ? window_->screen() : nullptr;
    if (screen_) {
        screenConnections_.push_back(connect(screen_, &QScreen::refreshRateChanged, this, [this] { refresh(); }));
        screenConnections_.push_back(connect(screen_, &QScreen::geometryChanged, this, [this] { refresh(); }));
        screenConnections_.push_back(connect(screen_, &QScreen::physicalDotsPerInchChanged, this, [this] { refresh(); }));
        screenConnections_.push_back(connect(screen_, &QObject::destroyed, this, [this] {
            screen_ = nullptr;
            refresh();
        }));
    }
    refresh();
}

void DeckDisplayCapabilities::refresh() {
    applyRate(screen_ ? reader_(screen_) : 0);
    const auto& device = localDeckDeviceInfo();
    // A media sample with no preview leaves the host's previous screen in place.
    const auto next = screen_ ? deckDisplayPreview(device, screen_->name(), screen_->size(), screen_->devicePixelRatio())
                              : devicePreview(device, "unknown");
    if (next != preview_) {
        preview_ = next;
        emit displayPreviewChanged();
    }
}

void DeckDisplayCapabilities::applyRate(double rate) {
    const bool known = std::isfinite(rate) && rate > 0 && rate <= 1000;
    // Qt reports the current mode, not permission to switch display modes.
    const int limit = deckDisplayRateLimit(rate);
    rateLimit_->store(limit);
    const QVariantMap next{{"known", known}, {"refreshHz", known ? rate : 0}, {"maxFps", limit}};
    if (state_ != next) { state_ = next; emit stateChanged(); }
}

std::function<int()> DeckDisplayCapabilities::rateLimitReader() const {
    return [limit = rateLimit_] { return limit->load(); };
}

} // namespace nova::deck::runtime
