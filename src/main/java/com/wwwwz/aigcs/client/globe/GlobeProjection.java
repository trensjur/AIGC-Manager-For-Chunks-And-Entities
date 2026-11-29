package com.wwwwz.aigcs.client.globe;

import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.common.TranslatableEnum;

/**
 * Projection used to wrap the flat world map onto the planet sphere.
 * <p>
 * {@link #EQUAL_EARTH} matches the projection of AIGC`s Equal Earth Generator
 * (and is therefore the default), {@link #CRASTER_PARABOLIC} reproduces the
 * projection algorithm of the {@code tfc_eratosthenes} mod.
 */
public enum GlobeProjection implements TranslatableEnum {
    EQUAL_EARTH("screen.m4cne.globe.projection.equal_earth"),
    CRASTER_PARABOLIC("screen.m4cne.globe.projection.craster_parabolic");

    private final String translationKey;

    GlobeProjection(String translationKey) {
        this.translationKey = translationKey;
    }

    public String translationKey() {
        return this.translationKey;
    }

    public GlobeProjection next() {
        GlobeProjection[] values = values();
        return values[(this.ordinal() + 1) % values.length];
    }

    @Override
    public Component getTranslatedName() {
        return Component.translatable(this.translationKey);
    }
}
