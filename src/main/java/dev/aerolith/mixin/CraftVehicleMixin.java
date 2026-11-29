package dev.aerolith.mixin;

import dev.aerolith.CraftDeck;
import dev.aerolith.CraftEntity;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
abstract class CraftVehicleMixin {
    @Inject(method = "saveParentVehicle", at = @At("HEAD"), cancellable = true)
    private void aerolith$saveCraftReference(ValueOutput output, CallbackInfo callback) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        CraftEntity craft = player.getRootVehicle() instanceof CraftEntity vehicle ? vehicle
                : CraftDeck.isCoasting(player) ? null : CraftDeck.attached(player);
        if (craft == null) return;
        // The root craft is saved in the dimension; another full copy in the player file would go stale.
        ValueOutput vehicle = output.child("RootVehicle");
        vehicle.store("AerolithCraft", UUIDUtil.CODEC, craft.getUUID());
        vehicle.store("Attach", UUIDUtil.CODEC, (player.getVehicle() == null ? craft : player.getVehicle()).getUUID());
        callback.cancel();
    }

    @Inject(method = "loadAndSpawnParentVehicle", at = @At("HEAD"), cancellable = true)
    private void aerolith$reattachToCraft(ValueInput input, CallbackInfo callback) {
        ServerPlayer player = (ServerPlayer) (Object) this;
        var vehicle = input.childOrEmpty("RootVehicle");
        var reference = vehicle.read("AerolithCraft", UUIDUtil.CODEC);
        var uuid = reference.orElseGet(() -> vehicle.childOrEmpty("Entity").read("UUID", UUIDUtil.CODEC).orElse(null));
        if (uuid != null && player.level().getEntity(uuid) instanceof CraftEntity craft) {
            var attach = vehicle.read("Attach", UUIDUtil.CODEC).orElse(null);
            Entity seat = craft.getSelfAndPassengers().filter(entity -> entity.getUUID().equals(attach)).findFirst().orElse(craft);
            if (player.startRiding(seat, true, false)) player.level().getChunkSource().move(player);
            callback.cancel();
        } else if (reference.isPresent()) {
            callback.cancel();
        }
    }
}
