#include "runtime/deck_device_info.h"
#include <QFile>
#include <QStringList>
#include <algorithm>

namespace nova::deck::runtime {
namespace {
QString firmwareString(const QString& path) {
    QFile file(path);
    if (!file.open(QIODevice::ReadOnly)) return {};
    return QString::fromUtf8(file.read(256).split('\0').first()).trimmed();
}
}

DeckDeviceInfo deckDeviceInfo(const QString& vendor, QString model, int chassis, const QString& deviceTreeChassis, bool frameMode) {
    model = model.trimmed();
    static const QStringList placeholders{"unknown", "none", "not specified", "system product name",
        "default string", "to be filled by o.e.m.", "to be filled by oem"};
    if (placeholders.contains(model, Qt::CaseInsensitive) || model.toUtf8().size() > 128 ||
        std::any_of(model.cbegin(), model.cend(), [](QChar c) { return c.category() == QChar::Other_Control; })) model.clear();
    const bool steamDeck = vendor.contains("Valve", Qt::CaseInsensitive) &&
        (model == "Jupiter" || model == "Galileo" || model.contains("Steam Deck", Qt::CaseInsensitive));
    QString deviceClass = "unknown";
    if (frameMode) deviceClass = "headset";
    else if (steamDeck) deviceClass = "handheld";
    else if (deviceTreeChassis == "television") deviceClass = "tv";
    else if (deviceTreeChassis == "handset") deviceClass = "phone";
    else if (deviceTreeChassis == "convertible") deviceClass = "laptop";
    else if (deviceTreeChassis == "all-in-one") deviceClass = "desktop";
    else if (QStringList{"laptop", "desktop", "handheld", "tablet", "headset"}.contains(deviceTreeChassis))
        deviceClass = deviceTreeChassis;
    else {
        // SMBIOS System Enclosure (type 3), as exported by Linux DMI.
        switch (chassis) {
        case 8: case 9: case 10: case 14: case 31: case 32: deviceClass = "laptop"; break;
        case 3: case 4: case 5: case 6: case 7: case 13: case 15: case 35: case 36: deviceClass = "desktop"; break;
        case 11: deviceClass = "handheld"; break;
        case 30: deviceClass = "tablet"; break;
        }
    }
    return {deviceClass, model, steamDeck, frameMode};
}

const DeckDeviceInfo& localDeckDeviceInfo() {
    static const auto info = [] {
        auto model = firmwareString("/sys/class/dmi/id/product_name");
        if (model.isEmpty()) model = firmwareString("/sys/firmware/devicetree/base/model");
        return deckDeviceInfo(firmwareString("/sys/class/dmi/id/sys_vendor"), model,
            firmwareString("/sys/class/dmi/id/chassis_type").toInt(),
            firmwareString("/sys/firmware/devicetree/base/chassis-type"), qgetenv("NOVA_DECK_FRAME_V4L2") == "1");
    }();
    return info;
}
}
