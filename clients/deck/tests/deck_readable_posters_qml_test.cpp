#include "runtime/deck_library_artwork.h"
#include "runtime/deck_play_settings.h"

#include <QCryptographicHash>
#include <QDir>
#include <QFile>
#include <QGuiApplication>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QQmlComponent>
#include <QQmlContext>
#include <QQmlEngine>
#include <QQuickItem>
#include <QQuickWindow>
#include <QTemporaryDir>
#include <QTest>
#include <iostream>
#include <mutex>

using namespace nova::deck;

namespace {
void require(bool ok, const QString& message) {
    if (!ok) { std::cerr << message.toStdString() << std::endl; std::exit(1); }
}
QByteArray asset(const char* name) {
    QFile file(QDir(NOVA_POSTER_FIXTURES).filePath(name));
    require(file.open(QIODevice::ReadOnly), file.fileName());
    return file.readAll();
}
QQuickItem* find(QQuickItem* root, const std::function<bool(QQuickItem*)>& match) {
    if (!root) return nullptr;
    if (match(root)) return root;
    for (auto* child : root->childItems()) if (auto* result = find(child, match)) return result;
    return nullptr;
}
}

int main(int argc, char** argv) {
    QTemporaryDir config;
    require(config.isValid(), "isolated preferences unavailable");
    qputenv("XDG_CONFIG_HOME", config.path().toUtf8());
    QGuiApplication app(argc, argv);
    app.setOrganizationName("NovaTests");
    app.setApplicationName("ReadablePosters");
    const QString captureDir = qEnvironmentVariable("NOVA_POSTER_CAPTURES");
    runtime::DeckPlaySettings settings(config.filePath("play.ini"));
    const auto stock = asset("stock.png"), textless = asset("textless.png"), manual = asset("manual.png");
    require(stock != textless && QImage::fromData(stock) == QImage::fromData(textless) &&
        !QImage::fromData(stock).isNull(), "same-pixel, different-byte control is invalid");
    auto page = QJsonDocument::fromJson(asset("games.json")).object();
    const auto rows = page["games"].toArray();
    QStringList ids, titles;
    for (const auto& row : rows) { ids << row.toObject()["id"].toString(); titles << row.toObject()["name"].toString(); }
    require(ids.size() == 6, "incorrect fixture");
    backend::DeckLiveHostLibrarySnapshot snapshot;
    snapshot.selectedHostId = "4f038532-b37d-4511-8309-e243df448bfd";
    std::mutex guard;
    QStringList requests;
    runtime::DeckNativeTargetResolver resolver = [&](const QString& host, const QString& id)
        -> std::optional<runtime::DeckNativeLaunchTarget> {
        const auto index = ids.indexOf(id);
        if (host.toStdString() != snapshot.selectedHostId || index < 0) return {};
        runtime::DeckNativeLaunchTarget target;
        target.fetch = [&, index](const std::string& route) {
            const QString path = QString::fromStdString(route);
            const QString base = "/polaris/v1/games/" + ids[index];
            QByteArray bytes;
            if (path == base + "/cover") {
                if (index == 0 || index == 1) bytes = stock;
                if (index == 2) bytes = stock.left(25);
                if (index == 4) bytes = textless;
            } else if (index == 5 && path == base + "/artwork/poster") bytes = manual;
            else if (index == 0 && path == base + "/artwork/poster?revision=saved-1") bytes = manual;
            else if (index == 0 && path == base + "/artwork/poster?revision=saved-2") bytes = textless;
            const int status = bytes.isEmpty() ? 404 : 200;
            std::lock_guard lock(guard);
            requests << path;
            std::cout << "GET " << path.toStdString() << " " << status << " " << bytes.size() << " "
                      << QCryptographicHash::hash(bytes, QCryptographicHash::Sha256).toHex().constData() << std::endl;
            return stream::DeckHttpResponse{true, status, bytes.toStdString()};
        };
        return target;
    };
    QQmlEngine engine;
    auto* provider = new runtime::DeckLibraryArtwork;
    engine.addImageProvider("library-art", provider);
    engine.rootContext()->setContextProperty("settings", &settings);
    const auto publish = [&] {
        const auto parsed = polaris::parseGamesPage(QJsonDocument(page).toJson().toStdString());
        require(parsed && parsed->games.size() == 6, "paired catalog parser lost a game");
        snapshot.library.games.clear();
        QVariantList shown;
        for (const auto& game : parsed->games) {
            snapshot.library.games.push_back(backend::toLibraryGame(game));
            shown << QVariantMap{{"id", QString::fromStdString(game.id)}, {"appId", game.appId},
                                 {"title", QString::fromStdString(game.name)}, {"source", QString::fromStdString(game.source)},
                                 {"category", QString::fromStdString(game.category)}, {"spaceId", QString::fromStdString(game.spaceId)},
                                 {"steamBigPicture", snapshot.library.games.back().steamBigPicture}};
        }
        return provider->publish(snapshot, resolver, shown);
    };
    auto published = publish();
    QQmlComponent component(&engine);
    component.setData("import QtQuick\nimport QtQuick.Controls\nimport \"" +
        QUrl::fromLocalFile(NOVA_DECK_QML_DIRECTORY).toEncoded() + "\"\n" + R"(
        ApplicationWindow {
            width: 1280; height: 800; visible: true
            property var rows: []
            property string playedId: ""
            property int playedAppId: 0
            function refresh(next) { library.prepare(true); rows = next; library.apply() }
            function reduce() { NovaTheme.setReduceMotion(true) }
            LibraryBrowser {
                id: library; objectName: "library"; anchors.fill: parent
                settingsProvider: settings; games: rows
                host: ({id: "4f038532-b37d-4511-8309-e243df448bfd", displayName: "Fixture PC"})
                refreshState: ({busy: false, failed: false, destinationPlayable: true})
                onPlayRequested: game => { playedId = game.id; playedAppId = game.appId }
            }
        }
    )", QUrl());
    std::unique_ptr<QObject> root;
    QQuickWindow* window = nullptr;
    auto open = [&] {
        root.reset(component.createWithInitialProperties({{"rows", published}}));
        require(bool(root), component.errorString());
        window = qobject_cast<QQuickWindow*>(root.get());
        require(window, "no native library window");
        QTest::qWait(120);
    };
    open();
    const auto named = [&](const QString& name) { return find(window->contentItem(), [&](auto* i) { return i->objectName() == name; }); };
    const auto capture = [&](const QString& name) {
        if (captureDir.isEmpty()) return;
        QTest::qWait(100);
        require(window->grabWindow().save(QDir(captureDir).filePath(name + ".png")), "native screenshot failed");
    };
    const auto inspect = [&](int index) {
        QQuickItem* title = nullptr;
        QQuickItem* image = nullptr;
        const auto ready = [&] {
            auto* button = named(ids[index]);
            image = named("poster-art-" + ids[index]);
            title = named("poster-title-" + ids[index]);
            return button && image && image->property("status").toInt() != 2 &&
                (image->property("status").toInt() == 1 || (title && title->isVisible()));
        };
        require(QTest::qWaitFor(ready, 5000), "tile did not settle " + ids[index]);
        const bool fallback = title && title->isVisible();
        std::cout << "readback " << ids[index].toStdString() << " " << titles[index].toStdString()
                  << " status=" << image->property("status").toInt() << " title=" << fallback << std::endl;
        if (fallback) {
            auto* mark = named("poster-mark-" + ids[index]);
            auto* rule = named("poster-rule-" + ids[index]);
            const auto* field = title->parentItem();
            require(mark && rule && field && title->property("text").toString() == titles[index] &&
                    !title->property("truncated").toBool() && title->property("contentHeight").toReal() <= title->height() + 1,
                    "full title or brand missing " + ids[index]);
            require(mark->property("status").toInt() == 1 && field->property("color").value<QColor>() == QColor("#2A2840") &&
                    std::abs(title->y() + title->height() - field->height() * 0.775) < 1 &&
                    std::abs(mark->width() - field->width() * 0.28) < 1 && rule->y() >= mark->y() + mark->height(),
                    "cover bounds or brand asset incorrect " + ids[index]);
            const bool rtl = titles[index].isRightToLeft();
            require(std::abs(mark->x() - field->width() * 0.1) < 1 &&
                    std::abs(rule->x() - field->width() * (rtl ? 0.81 : 0.1)) < 1, "wrong reading direction " + ids[index]);
        }
        return fallback;
    };
    auto* filter = named("library-filter-all");
    require(filter, "filter missing"); filter->forceActiveFocus();
    std::vector<bool> before;
    for (int i = 0; i < ids.size(); ++i) before.push_back(inspect(i));
    capture("01-library-before-focus");
    require(before == std::vector<bool>{true,true,true,true,false,false}, "stock cover hid the full title or genuine art was replaced");
    require(filter->hasActiveFocus(), "a poster consumed focus during decoding");
    {
        std::lock_guard lock(guard);
        require(!requests.contains("/polaris/v1/games/" + ids[0] + "/cover"), "requested known missing poster");
    }
    require(QMetaObject::invokeMethod(root.get(), "reduce"), "Reduce Motion missing");
    window->resize(960, 540);
    QTest::qWait(160);
    for (int i = 0; i < 4; ++i) require(inspect(i), "handheld title missing");
    capture("02-handheld-reduced-motion");
    auto* library = named("library");
    for (int i = 0; i < ids.size(); ++i) {
        auto* tile = named(ids[i]);
        require(tile, "missing tile");
        tile->forceActiveFocus();
        QTest::keyClick(window, Qt::Key_Return);
        QTest::qWait(40);
        require(library->property("detailOpen").toBool() && library->property("selectedId").toString() == ids[i], "wrong detail identity");
        auto* play = named("game-detail-play"); require(play, "Play missing"); play->forceActiveFocus();
        QTest::keyClick(window, Qt::Key_Space);
        QTest::qWait(30);
        const auto played = root->property("playedId").toString();
        const int appId = root->property("playedAppId").toInt();
        std::cout << "Play " << played.toStdString() << " appId=" << appId << std::endl;
        require(played == ids[i] && appId == 9101 + i, "wrong game passed to Play " + ids[i]);
        require(QMetaObject::invokeMethod(library, "back"), "back missing");
        QTest::qWait(30);
    }
    for (int revision : {1, 2}) {
        auto changed = rows; auto first = changed[0].toObject();
        const auto rev = QStringLiteral("saved-%1").arg(revision);
        const auto route = "/polaris/v1/games/" + ids[0] + "/artwork/poster?revision=" + rev;
        first["poster_available"] = true;
        first["artwork"] = QJsonObject{{"version",1},{"revision",rev},{"assets",QJsonObject{{"poster",QJsonObject{{"cached",true},{"url",route}}}}}};
        changed[0] = first; page["games"] = changed;
        published = publish();
        require(QMetaObject::invokeMethod(root.get(), "refresh", Q_ARG(QVariant, published)), "refresh unavailable");
        require(!inspect(0) && !inspect(5), "saved cover did not replace title or manual cover changed");
        const auto uri = published.front().toMap().value("poster").toString();
        require(provider->requestImage(uri.section('/',-1), nullptr, {}) == QImage::fromData(revision == 1 ? manual : textless), "saved pixels changed");
        capture(revision == 1 ? "03-saved" : "04-replaced");
    }
    open();
    require(!inspect(0) && !inspect(4) && !inspect(5), "reopen lost saved or same-name cover");
    capture("05-reopened");

    // A publisher utility can lose its image. Its title also belongs to an unrelated game.
    auto controls = rows;
    for (int i = 0; i < 4; ++i) {
        auto row = controls[i].toObject();
        row["name"] = "Steam Big Picture";
        row["poster_available"] = false;
        if (i == 0) row["steam_big_picture"] = true;
        if (i == 2) row["category"] = "utility";
        if (i == 3) row["source"] = "desktop";
        controls[i] = row;
    }
    page["games"] = controls;
    published = publish();
    require(QMetaObject::invokeMethod(root.get(), "refresh", Q_ARG(QVariant, published)), "utility controls unavailable");
    require(QTest::qWaitFor([&] {
        for (int i = 0; i < 4; ++i) {
            auto* title = named("poster-title-" + ids[i]);
            if (!title || !title->isVisible() || title->property("text").toString() != "Steam Big Picture") return false;
            if ((named("poster-mark-" + ids[i]) != nullptr) != (i == 1)) return false;
        }
        return true;
    }, 5000), "utility status or ordinary same-title game was misclassified");
    capture("06-utility-and-game-namesakes");
}
