package com.aeroportal.compat.create.bridge;

import com.simibubi.create.content.contraptions.pulley.PulleyBlockEntity;

public interface LiftHost {
    LiftDrive aeroportal$drive();

    static LiftDrive of(PulleyBlockEntity pulley) {
        return ((LiftHost) pulley).aeroportal$drive();
    }
}
