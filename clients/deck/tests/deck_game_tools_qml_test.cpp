#include "deck_game_tools_fixture.h"
#include "runtime/deck_play_settings.h"
#include "runtime/deck_game_shortcuts.h"
#include <QGuiApplication>
#include <QElapsedTimer>
#include <QQmlEngine>
#include <QQmlContext>
#include <QQmlComponent>
#include <QQuickWindow>
#include <QQuickItem>
#include <QQuickImageProvider>
#include <QTest>
#include <QTemporaryDir>
#include <QPainter>
#include <iostream>
using namespace nova::deck::runtime;
namespace {
void check(bool ok, const char* message) { if (!ok) { std::cerr << message << '\n'; std::abort(); } }
void settle() { QTest::qWait(150); }
void wait(const std::function<bool()>& done) { QElapsedTimer t; t.start(); while (!done() && t.elapsed() < 6000) QTest::qWait(20); check(done(),"UI wait timed out"); settle(); }
QQuickItem* find(QQuickItem* parent, const QString& name) { if (parent->objectName() == name) return parent; for (auto* child : parent->childItems()) if (auto* result = find(child,name)) return result; return nullptr; }
class Artwork final : public QQuickImageProvider {
public: Artwork(): QQuickImageProvider(Image) {}
QImage requestImage(const QString& id,QSize* size,const QSize&) override {
    QImage img(300,450,QImage::Format_RGB32); img.fill(QColor("#254459")); QPainter p(&img);
    p.setPen(QColor("#F3DDB5")); p.setFont(QFont("Sans",24)); p.drawText(img.rect(),Qt::AlignCenter, "MOONLIT\nHARBOR\n" + id);
    if(size)*size=img.size(); return img;
}};
}
int main(int argc,char** argv) {
    QTemporaryDir config; qputenv("XDG_CONFIG_HOME",config.path().toUtf8()); QGuiApplication app(argc,argv);
    QCoreApplication::setOrganizationName("NovaDeckTests"); QCoreApplication::setApplicationName("GameTools");
    std::atomic<int> probeCalls{0};
    std::atomic<bool> probeMayFinish{false};
    game_tools_fixture::Host host; DeckGameTools tools; DeckPlaySettings settings(config.filePath("play.ini")); DeckGameShortcuts shortcuts;
    settings.setVideoDecodeSupport({.h264={4096,4096},.hevc={1920,1200}});
#ifdef NOVA_DECK_BUILD_PYROWAVE
    settings.setPyrowaveProbe([&] {
        ++probeCalls;
        QElapsedTimer deadline; deadline.start();
        while (!probeMayFinish && deadline.elapsed() < 5000) QThread::msleep(1);
        return nova::deck::stream::DeckPyrowaveProbeResult{{1920, 1200}, {}};
    });
#endif
    tools.setTarget("host",host.resolver());
    tools.setPreviewPublisher([](const auto&,const auto&,QVariantList items) { int index=0; for(auto& raw:items) {auto value=raw.toMap(); value.remove("previewPath"); value["preview"]="image://art/"+QString::number(index++);raw=value;}return items;});
    QQmlEngine engine; engine.addImageProvider("art",new Artwork);
    engine.rootContext()->setContextProperty("tools",&tools); engine.rootContext()->setContextProperty("settings",&settings); engine.rootContext()->setContextProperty("shortcuts",&shortcuts);
    bool warnings=false;
    QObject::connect(&engine,&QQmlEngine::warnings,[&](const QList<QQmlError>& errors){warnings=true;for(const auto& error:errors)std::cerr<<error.toString().toStdString()<<'\n';});
    QQmlComponent component(&engine);
    component.setData("import QtQuick\nimport QtQuick.Controls\nimport \""+QUrl::fromLocalFile(NOVA_DECK_QML_DIRECTORY).toEncoded()+"\"\n"+R"(
        ApplicationWindow {
            width:1280; height:800; visible:true; color:NovaTheme.window
            function large() { NovaTheme.setFontScale(1.3) }
            function art() { studio.open() }
            function steam() { steamSheet.open() }
            PlaySetup {
                id:setup; anchors.fill:parent; settingsProvider:settings; gameTools:tools
                hostId:"host"; gameId:"game"; hostName:"Living Room PC"; gameTitle:"Moonlit Harbor"
                displayCapabilities: ({known:true,refreshHz:90})
                Component.onCompleted: prepare()
            }
            ArtworkStudio { id:studio; controller:tools; settingsProvider:settings; hostId:"host"; game:({id:"game",title:"Moonlit Harbor",poster:"image://art/current",hero:"image://art/backdrop",logo:"image://art/logo",icon:"image://art/icon",customMatch:true,customArtworkKinds:["poster"]}) }
            GameShortcut { id:steamSheet; controller:shortcuts; game:({id:"game",title:"Moonlit Harbor"}) }
        }
    )",QUrl());
    auto root=std::unique_ptr<QObject>(component.create()); if(!root)std::cerr<<component.errorString().toStdString(); check(bool(root),"QML failed");
    auto* window=qobject_cast<QQuickWindow*>(root.get()); check(window,"no window");
    const auto item=[&](const char* name){auto* result=find(window->contentItem(),name);check(result,name);return result;};
    const auto capture=[&](const char* name){if(argc>1){QDir().mkpath(argv[1]);check(window->grabWindow().save(QString::fromLocal8Bit(argv[1])+"/"+name+".png"),"capture failed");}};
    wait([&]{return !tools.busy();});
    check(!warnings,"initial QML warnings");
    auto* encoder=item("play-setup-encoder"); encoder->forceActiveFocus(); settle(); QTest::keyClick(window,Qt::Key_Return);
    auto* picker=root->findChild<QObject*>("play-setup-picker");check(picker,"encoder picker missing");
    auto* setup=root->findChild<QObject*>("play-setup");check(setup,"play setup missing");
    const auto setupState = [&] { QVariant state; check(QMetaObject::invokeMethod(setup,"state",Q_RETURN_ARG(QVariant,state)),"setup state unavailable"); return state.toMap(); };
    wait([&]{return picker->property("opened").toBool();});
    // Saving schedules a debounced review. Idle can be true before it starts;
    // wait for this plan reply before interacting with the host-dependent row.
    const auto previousPlans = host.planRequests.load();
    QTest::keyClick(window,Qt::Key_Down);QTest::keyClick(window,Qt::Key_Return);
    wait([&]{return host.planRequests.load() > previousPlans && !tools.busy();});
    check(settings.load("host","game")["configuration"].toMap()["encoderBackend"]=="vaapi","D-pad encoder not saved");
    check(window->activeFocusItem()==encoder,"host review stole encoder focus");
    // Open Tuning while the host plan is being reviewed again. Saving a choice restarts a 150 ms
    // timer that reviews the plan, and a review clears it first, so a device slower than this one
    // reaches the row with no plan in hand. It must still offer every preset: the host described
    // this game a moment ago and is being asked to confirm, which is not new information about it.
    host.hold = true; check(tools.review(settings.load("host","game")["configuration"].toMap()),"review refused");
    wait([&]{return setupState()["hostPlan"].toMap()["plan"].toMap().isEmpty();});
    item("play-setup-tuning")->forceActiveFocus();QTest::keyClick(window,Qt::Key_Return);
    wait([&]{return picker->property("opened").toBool();});
    check(picker->property("choices").toList().size()>1,"Tuning offered one preset while the plan was under review");
    host.hold = false;
    QTest::keyClick(window,Qt::Key_Down);QTest::keyClick(window,Qt::Key_Return);wait([&]{return !tools.busy();});
    check(settings.load("host","game")["configuration"].toMap()["profilePreference"]=="quality","preset not saved");
    const auto effectiveFps = [&] { return setupState()["streamPlan"].toMap()["configuration"].toMap()["fps"].toInt(); };
    check(settings.saveChoice("host","game",{{"profilePreference","high_fps"}}),"High FPS save failed");
    QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();}); check(effectiveFps()==60,"High FPS bypassed unknown host frame-rate support");
    setup->setProperty("streamCapabilities",QVariantMap{{"h264",true},{"maxFps",120}}); settle();
    check(effectiveFps()==90,"High FPS ignored available display and host rates");
    setup->setProperty("displayCapabilities",QVariantMap{{"known",true},{"refreshHz",75}}); settle();
    check(effectiveFps()==75,"High FPS ignored current 75 Hz mode");
    setup->setProperty("displayCapabilities",QVariantMap{{"known",true},{"refreshHz",90}}); settle();
    check(settings.saveChoice("host","game",{{"fps",30}}),"explicit FPS save failed");
    QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();}); check(effectiveFps()==30,"preset overrode explicit frame rate");
    check(settings.resetChoice("host","game","fps") && settings.saveChoice("host","game",{{"profilePreference","quality"}}),"fixture reset failed");
    QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();}); item("play-setup-tuning")->forceActiveFocus(); settle();
    capture("play-setup-1280");
    QMetaObject::invokeMethod(root.get(),"large");window->resize(960,600);settle();capture("play-setup-960-large");
    const auto codecChoices = [&] { return setupState()["streamPlan"].toMap()["codecs"].toList(); };
    const auto chooseCodec = [&](const QString& codec) {
        item("play-setup-codec")->forceActiveFocus(); QTest::keyClick(window,Qt::Key_Return);
        wait([&]{return picker->property("opened").toBool();});
        const auto choices = codecChoices(); int index = -1;
        for (int i=0; i<choices.size(); ++i) if (choices[i].toMap()["videoCodec"]==codec) index=i;
        check(index>=0,"requested codec missing from picker");
        item(qPrintable(QString("play-setup-choice-%1").arg(index)))->forceActiveFocus();
        if (codec == "pyrowave") { settle(); capture("video-codec-pyrowave-960-large"); }
        QTest::keyClick(window,Qt::Key_Return); wait([&]{return !tools.busy();});
        check(settings.load("host","game")["configuration"].toMap()["videoCodec"]==codec,"codec choice not saved");
    };
    setup->setProperty("streamCapabilities",QVariantMap{{"h264",true},{"hevc",true},{"pyrowave",true},{"maxFps",120}}); settle();
    check(settings.saveChoice("host","game",{{"encoderBackend","nvenc"}}),"saved encoder setup failed");
    QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();});
    check(!setupState()["setupAllowed"].toBool(),"unavailable saved encoder admitted");
#ifdef NOVA_DECK_BUILD_PYROWAVE
    check(probeCalls == 0, "opening Play Setup or browsing codecs probed PyroWave");
    host.advice={{"version",1},{"width",1280},{"height",800},{"fps",60},{"raise_goal_kbps",121125},{"cap_kbps",300000},{"raise_goal_limited_by","advice"}};
    chooseCodec("pyrowave");
    check(!setupState()["streamPlan"].toMap()["playable"].toBool(), "pending probe enabled Play");
    probeMayFinish = true;
    wait([&] { return setupState()["streamPlan"].toMap()["playable"].toBool(); });
    check(probeCalls == 1, "QML plan refresh repeated the probe");
    // Probe completion changes the effective plan and starts another debounced
    // review. Wait for its host response, rather than the earlier idle window.
    wait([&] { return !tools.busy() && host.adviceRequests > 0
        && setup->property("recommendedKbps").toInt() == 121125; });
    check(setup->property("recommendedKbps").toInt()==121125 && setup->property("belowAdvice").toBool(),"host-first advice or low-picture warning missing");
    capture("play-setup-pyrowave-low-960-large");
    auto* recommend=item("play-setup-recommended-bitrate");
    check(recommend->isVisible(),"Also use recommended action missing");
    item("play-setup-bitrate")->forceActiveFocus();QTest::keyClick(window,Qt::Key_Down);settle();
    check(window->activeFocusItem()==recommend,"setup suggestion unreachable by controller");
    QTest::keyClick(window,Qt::Key_Return);wait([&]{return !tools.busy();});
    check(settings.load("host","game")["configuration"].toMap()["bitrateKbps"]==121125 && !setup->property("belowAdvice").toBool(),"suggestion did not save exact request or clear warning");
    check(window->activeFocusItem()==item("play-setup-bitrate"),"saved recommendation left controller focus on a hidden action");
    const auto pyroState=setupState(); const auto pyroConfig=pyroState["streamPlan"].toMap()["configuration"].toMap();
    check(pyroState["setupAllowed"].toBool() && pyroState["streamPlan"].toMap()["playable"].toBool(),"saved encoder blocked PyroWave");
    check(pyroConfig["encoderBackend"].toString().isEmpty() && pyroConfig["profilePreference"]=="quality","PyroWave review lost tuning or retained encoder");
    check(settings.load("host","game")["configuration"].toMap()["encoderBackend"]=="nvenc","PyroWave erased saved encoder");
    check(!encoder->isEnabled() && encoder->property("value").toString().contains("Vulkan")
        && encoder->property("scopeLabel")=="Selected by codec","PyroWave encoder row is misleading");
    for (const auto& raw:pyroState["readPlan"].toMap()["facts"].toList()) {
        const auto fact=raw.toMap(); if(fact["key"]=="Host plan")
            check(!fact["detail"].toString().contains("Codec:") && !fact["detail"].toString().contains("Color:"),"generic host plan contradicted PyroWave selection");
    }
    item("play-setup-codec")->forceActiveFocus(); QTest::keyClick(window,Qt::Key_Down); settle();
    check(window->activeFocusItem()==item("play-setup-tuning"),"D-pad focused fixed PyroWave encoder");
    capture("play-setup-pyrowave-960-large");
    chooseCodec("h264");
    check(encoder->isEnabled() && !setupState()["setupAllowed"].toBool()
        && setupState()["streamPlan"].toMap()["configuration"].toMap()["encoderBackend"]=="nvenc","switching codec failed to restore saved encoder");
    check(settings.saveChoice("host","game",{{"encoderBackend","vaapi"}}),"encoder reset failed");
    QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();});
    encoder->forceActiveFocus(); QTest::keyClick(window,Qt::Key_Return);
    wait([&]{return picker->property("opened").toBool();});
    check(settings.saveChoice("host","game",{{"videoCodec","pyrowave"}}),"external codec save failed");
    QMetaObject::invokeMethod(setup,"reloadChoices"); wait([&]{return !tools.busy();});
    check(!picker->property("opened").toBool(),"stale encoder picker remained open");
    check(window->activeFocusItem()==item("play-setup-codec"),"stale encoder picker did not return focus to codec");
    setup->setProperty("streamCapabilities",QVariantMap{{"h264",true},{"maxFps",120}}); settle();
    check(!setupState()["streamPlan"].toMap()["playable"].toBool()
        && setupState()["streamPlan"].toMap()["reason"].toString().contains("PC"),"withdrawn host codec stayed playable or lacked guidance");
    check(settings.load("host","game")["configuration"].toMap()["videoCodec"]=="pyrowave","capability withdrawal erased codec preference");
    chooseCodec("h264");
#else
    const auto pyroChoice = codecChoices().last().toMap();
    check(pyroChoice["videoCodec"] == "pyrowave" && pyroChoice["available"] == false && pyroChoice["detail"].toString().contains("build"),
        "disabled build hid PyroWave or offered to start it");
#endif
    check(settings.saveChoice("host","game",{{"encoderBackend","vaapi"}}),"final encoder reset failed");
    QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();});
    // Polaris #586: the host's Steam launch sentence, as sent, under the Steam row. At 960x600 with
    // 130% text, moving Down from that row to Reset brings the notice into view; a blank sentence
    // shows nothing. Scrolling here is immediate, so reduced motion has nothing to skip.
    auto* steamRow=item("play-setup-steam"); auto* steamNotice=item("play-setup-steam-notice");
    check(steamRow->isVisible() && steamNotice->isVisible()
        && steamNotice->property("text")=="Steam may ask you to choose a launch option on your PC.","host Steam launch notice hidden or reworded");
    const auto inView=[&](QQuickItem* target) {
        QQuickItem* viewport=target->parentItem(); while(viewport && !viewport->inherits("QQuickFlickable")) viewport=viewport->parentItem();
        check(viewport,"Steam notice is outside a scroll view");
        const auto top=target->mapToItem(viewport,QPointF(0,0)).y();
        return top>=0 && top+target->height()<=viewport->height();
    };
    steamRow->forceActiveFocus(); settle(); check(window->activeFocusItem()==steamRow,"Steam row unreachable");
    QTest::keyClick(window,Qt::Key_Down); settle();
    check(window->activeFocusItem()==item("play-setup-reset") && inView(steamNotice),"Down from the Steam row left its notice out of view");
    capture("play-setup-steam-notice-960-large");
    host.steamReason=" \n\t "; QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();});
    check(steamRow->isVisible() && !steamNotice->isVisible(),"a blank host Steam sentence left an empty notice");
    host.steamReason="Steam may ask you to choose a launch option on your PC."; QMetaObject::invokeMethod(setup,"prepare"); wait([&]{return !tools.busy();});
    QMetaObject::invokeMethod(root.get(),"art");wait([&]{return !tools.busy();});
    const auto compare = [&](bool draft) {
        check(find(window->contentItem(),"artwork-saved"), "saved artwork missing");
        check(bool(find(window->contentItem(),"artwork-draft")) == draft, "unexpected draft artwork");
    };
    const auto source = [&](const char* composition, const char* role) {
        return item(qPrintable(QString("artwork-%1-%2").arg(composition,role)))->property("source").toUrl().toString();
    };
    const auto activate = [&](const char* name) {
        item(name)->forceActiveFocus();
        QTest::keyClick(window,Qt::Key_Return);
        settle();
    };
    compare(false);
    capture("artwork-saved");
    for (const char* role : {"poster","hero","logo","icon"})
        check(!source("saved",role).isEmpty(),"saved composition missing a role");
    activate("artwork-reset");
    compare(true);
    check(source("draft","poster").isEmpty() && source("draft","icon") == source("saved","icon"),"clear draft lost the wrong role");
    check(host.writes == 0,"clear preview wrote the host");
    activate("artwork-discard");
    compare(false);
    auto* search=item("artwork-search");search->forceActiveFocus();QTest::keyClick(window,Qt::Key_Return);wait([&]{return !tools.busy();});
    QTest::keyClick(window,Qt::Key_Down);settle();check(window->activeFocusItem()==item("artwork-result-0"),"search to candidate focus lost");
    compare(false);
    QTest::keyClick(window,Qt::Key_Return);wait([&]{return !tools.busy();});
    auto* choice=item("artwork-result-0");choice->forceActiveFocus();settle();
    compare(false);
    auto* touch=QTest::createTouchDevice();const auto point=choice->mapToScene(QPointF(choice->width()/2,choice->height()/2)).toPoint();
    QTest::touchEvent(window,touch).press(0,point,window).commit();QTest::touchEvent(window,touch).release(0,point,window).commit();settle();
    compare(true);
    check(source("draft","poster") == "image://art/0","chosen poster absent");
    for (const char* role : {"hero","logo","icon"})
        check(source("draft",role) == source("saved",role),"poster choice changed a different role");
    activate("artwork-result-1");
    check(source("draft","poster") == "image://art/1","second image of same game did not replace draft");
    activate("artwork-result-1");
    compare(false);
    activate("artwork-result-0");
    check(tools.state()["canApply"].toBool() && host.writes==0,"touch preview saved before apply");
    capture("artwork-960-large");window->resize(1280,800);settle();capture("artwork-1280-large");
    activate("artwork-apply");
    wait([&]{return !tools.busy();});
    compare(false);
    check(host.writes==1,"explicit apply not sent once");
    QTest::keyClick(window,Qt::Key_Escape);settle();
    QMetaObject::invokeMethod(root.get(),"steam");settle();capture("steam-entry-1280-large");
    QTest::keyClick(window,Qt::Key_Escape);settle();
    check(!warnings,"production screens emitted QML warnings");
    std::cout<<"Play Setup and Artwork Studio D-pad/touch, explicit apply, 130% text and Steam sheet passed.\n";
}
