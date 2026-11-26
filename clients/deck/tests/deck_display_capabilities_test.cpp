#include "runtime/deck_display_capabilities.h"
#include <QGuiApplication>
#include <QTemporaryFile>
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <limits>
#include <thread>

using namespace nova::deck::runtime;
namespace { void require(bool ok, const char* message) { if (!ok) { std::cerr << message << '\n'; std::exit(1); } } }

int main(int argc, char** argv) {
    QTemporaryFile topology;
    require(topology.open(), "cannot create test screens");
    topology.write(R"({"screens":[{"name":"eDP-1","width":1280,"height":800},
        {"name":"HDMI-A-1","x":1280,"width":1080,"height":1920}]})");
    topology.close();
    qputenv("QT_QPA_PLATFORM", "offscreen:configfile=" + topology.fileName().toUtf8());
    qunsetenv("NOVA_DECK_FRAME_V4L2");
    QGuiApplication app(argc, argv);
    const auto deck = deckDeviceInfo("Valve", "Galileo", 0, {}, false);
    const auto laptop = deckDeviceInfo("Framework", "Laptop 13", 10, {}, false);
    const auto desktop = deckDeviceInfo("", "System Product Name", 3, {}, false);
    const auto frame = deckDeviceInfo("", "", 0, "headset", true);
    const auto tv = deckDeviceInfo("", "Fixture TV", 0, "television", false);
    require(deck.steamDeck && deck.deviceClass == "handheld" && deck.model == "Galileo", "Valve product identity lost");
    require(!deckDeviceInfo("Other", "Galileo", 0, {}, false).steamDeck, "unidentified Galileo counted as a Deck");
    require(laptop.deviceClass == "laptop" && desktop.deviceClass == "desktop" && desktop.model.isEmpty(), "chassis and model conflated");
    const auto builtIn = deckDisplayPreview(deck, "eDP-1", {800, 500}, 1.6);
    require(builtIn == QJsonObject{{"device_class", "handheld"}, {"output", "builtin"}, {"model", "Galileo"},
        {"width", 1280}, {"height", 800}}, "scaled Deck display lost its actual pixels");
    const auto external = deckDisplayPreview(laptop, "HDMI-A-1", {1080, 1920}, 1);
    require(external == QJsonObject{{"device_class", "laptop"}, {"model", "Laptop 13"}, {"output", "external"},
        {"width", 1080}, {"height", 1920}}, "rotated external display became the laptop panel or a TV");
    require(deckDisplayPreview(desktop, "DP-2-1", {0, 1080}, 1) == QJsonObject{{"device_class", "desktop"}, {"output", "external"}},
        "missing panel size was invented");
    require(deckDisplayPreview(tv, "DSI-1", {}, 0).value("output") == "tv", "explicit television chassis and internal screen lost");
    require(deckDisplayPreview(tv, "HDMI-0", {}, 1).value("output") == "external", "TV chassis swallowed external output");
    require(deckDisplayPreview(frame, "gamescope", {1920, 1080}, 1).value("output") == "virtual_screen", "Frame 2D screen lost");
    require(deckDisplayPreview(frame, "HDMI-A-2", {}, 0).value("output") == "external", "wired Frame output lost");
    const auto opaque = deckDisplayPreview(deckDeviceInfo("", "", 0, {}, false), "XWAYLAND0", {1920, 1080}, 1);
    require(opaque == QJsonObject{{"device_class", "unknown"}, {"output", "unknown"}}, "synthetic screen became a physical panel");
    double reported = 90;
    std::function<int()> retained;
    {
        DeckDisplayCapabilities display([&](QScreen*) { return reported; });
        retained = display.rateLimitReader();
        require(retained() == 60 && !display.state().value("known").toBool(), "missing window inferred a fast display");
        QScreen* panel = nullptr;
        QScreen* monitor = nullptr;
        for (auto* output : app.screens()) {
            if (output->name() == "eDP-1") panel = output;
            if (output->name() == "HDMI-A-1") monitor = output;
        }
        require(panel && monitor, "missing named test screens");
        auto window = std::make_unique<QWindow>(panel);
        QJsonObject published;
        QObject::connect(&display, &DeckDisplayCapabilities::displayPreviewChanged, [&] { published = display.displayPreview(); });
        display.watchWindow(window.get());
        const auto screen = window->screen();
        const auto expected = deckDisplayPreview(localDeckDeviceInfo(), screen->name(), screen->size(), screen->devicePixelRatio());
        require(published == expected && published.value("width").toInt() == qRound(screen->size().width() * screen->devicePixelRatio()),
            "active QWindow screen geometry did not reach the preview");
        require(app.screens().size() == 2 && published.value("output") == "builtin", "missing built-in screen fixture");
        window->setScreen(monitor);
        require(published.value("output") == "external" && published.value("width") == 1080 && published.value("height") == 1920,
            "moving the stream window to a portrait monitor retained its built-in screen");
        window->setScreen(screen);
        require(published == expected, "moving the stream back retained its external monitor");
        require(retained() == 90 && display.state().value("refreshHz") == 90, "active window rate not read");
        int changes = 0;
        QObject::connect(&display, &DeckDisplayCapabilities::stateChanged, [&] { ++changes; });
        display.refresh();
        require(changes == 0, "unchanged display churned UI state");
        for (const double hz : {40.0, 45.0, 50.0, 59.94, 60.0, 72.0, 75.0, 87.9, 88.0, 89.94, 90.0, 119.88, 120.0, 143.85, 144.0, 165.0, 239.76, 240.0, 360.0, 0.0, -1.0, 1001.0,
                std::numeric_limits<double>::quiet_NaN(), std::numeric_limits<double>::infinity()}) {
            reported = hz;
            // Exercise the real screen-signal binding, not only direct refresh.
            require(QMetaObject::invokeMethod(window->screen(), "refreshRateChanged", Q_ARG(qreal, hz)), "cannot signal display change");
            const bool known = std::isfinite(hz) && hz > 0 && hz <= 1000;
            const int expected = !known ? 60 : hz >= 358 ? 360 : hz >= 238 ? 240 : hz >= 163 ? 165
                : hz >= 142 ? 144 : hz >= 118 ? 120 : hz >= 88 ? 90 : hz >= 58 && hz < 60 ? 60 : static_cast<int>(std::floor(hz));
            require(display.state().value("known").toBool() == known && retained() == expected, "invalid refresh classification");
            std::thread worker([&] { require(retained() == expected, "worker did not observe rate change"); });
            worker.join();
        }
        reported = 90;
        display.refresh();
        window.reset();
        require(published == display.displayPreview() && published.value("output") == "unknown" &&
            published.value("device_class") == localDeckDeviceInfo().deviceClass &&
            !published.contains("width") && !published.contains("height"), "destroyed window retained its previous panel");
        require(!display.state().value("known").toBool() && retained() == 60, "removed window retained high FPS authority");
        QWindow replacement;
        display.watchWindow(&replacement);
        require(retained() == 90, "replacement window was not observed");
        require(display.state().size() == 3, "display identifiers leaked into public state");
    }
    require(retained() == 60, "destroyed display provider retained high FPS authority");
    QWindow window;
    DeckDisplayCapabilities real;
    real.watchWindow(&window);
    const auto actual = window.screen()->refreshRate();
    require(real.state().value("refreshHz").toDouble() == actual, "production reader did not use the window's screen");
    std::cout << "Display capabilities passed: current screen, rate signals, thresholds, removal and worker lifetime\n";
}
