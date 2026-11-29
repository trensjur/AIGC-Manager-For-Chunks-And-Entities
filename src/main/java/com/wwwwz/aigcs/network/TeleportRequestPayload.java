package com.wwwwz.aigcs.network;

import com.wwwwz.aigcs.AIGCsM4CnE;
import com.wwwwz.aigcs.server.SafePositions;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * Client -> server teleport request.
 * <p>
 * The server resolves a safe feet position (free feet and head, solid or fluid
 * floor) before teleporting, so map teleports can never place the player inside
 * a block. The permission matches the vanilla {@code /tp} requirement.
 */
@SuppressWarnings("null")
public record TeleportRequestPayload(ResourceLocation dimension, double x, double y, double z,
        boolean surface) implements CustomPacketPayload {

    public static final CustomPacketPayload.Type<TeleportRequestPayload> TYPE = new CustomPacketPayload.Type<>(
            ResourceLocation.fromNamespaceAndPath(AIGCsM4CnE.MODID, "teleport_request"));

    public static final StreamCodec<RegistryFriendlyByteBuf, TeleportRequestPayload> STREAM_CODEC = StreamCodec
            .of(
                    (buffer, payload) -> {
                        buffer.writeResourceLocation(payload.dimension);
                        buffer.writeDouble(payload.x);
                        buffer.writeDouble(payload.y);
                        buffer.writeDouble(payload.z);
                        buffer.writeBoolean(payload.surface);
                    },
                    buffer -> new TeleportRequestPayload(
                            buffer.readResourceLocation(),
                            buffer.readDouble(),
                            buffer.readDouble(),
                            buffer.readDouble(),
                            buffer.readBoolean()));

    @Override
    public CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(TeleportRequestPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)
                    || !(player.level() instanceof ServerLevel level)) {
                return;
            }
            if (!level.dimension().location().equals(payload.dimension)) {
                player.displayClientMessage(
                        Component.translatable("screen.m4cne.status.teleport_wrong_dimension"), true);
                return;
            }
            if (!player.hasPermissions(2)) {
                player.displayClientMessage(
                        Component.translatable("screen.m4cne.status.teleport_no_permission"), true);
                return;
            }
            int blockX = Mth.floor(payload.x);
            int blockZ = Mth.floor(payload.z);
            int safeY;
            if (payload.surface && level.dimension().equals(Level.NETHER)) {
                // The Nether heightmaps point at the bedrock roof, so start at
                // the player's own level and search the whole nether height.
                safeY = SafePositions.resolve(level, blockX, blockZ, Mth.floor(player.getY()), false,
                        96);
            } else if (payload.surface) {
                // Map teleports frequently point far outside the loaded area.
                // Load the destination chunk first, then walk down from the top
                // of the world to the highest standable surface block. This is
                // what prevents globe teleports from ending below the terrain.
                safeY = SafePositions.surfaceFromTop(level, blockX, blockZ);
            } else {
                // Cave layer teleports keep the requested Y (the map slice), but
                // the chunk still has to be loaded before the block states can be
                // checked.
                safeY = SafePositions.resolve(level, blockX, blockZ, Mth.floor(payload.y), false, 32);
            }
            if (safeY == Integer.MIN_VALUE) {
                player.displayClientMessage(
                        Component.translatable("screen.m4cne.status.teleport_no_safe_spot"), true);
                return;
            }
            player.teleportTo(level, payload.x, safeY, payload.z, player.getYRot(), player.getXRot());
        });
    }
}
