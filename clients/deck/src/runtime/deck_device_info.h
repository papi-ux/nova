#pragma once
#include <QString>

namespace nova::deck::runtime {

struct DeckDeviceInfo {
    QString deviceClass;
    QString model;
    bool steamDeck = false;
    bool frameMode = false;
};

DeckDeviceInfo deckDeviceInfo(const QString& vendor, QString model, int chassis, const QString& deviceTreeChassis, bool frameMode);
const DeckDeviceInfo& localDeckDeviceInfo();

}
