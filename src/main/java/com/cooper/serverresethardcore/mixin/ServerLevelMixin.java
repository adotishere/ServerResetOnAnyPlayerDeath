package com.cooper.serverresethardcore.mixin;

import com.cooper.serverresethardcore.RotatingWorldManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.WorldOptions;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerLevel.class)
abstract class ServerLevelMixin {
    // 26.4 also uses this seed to construct the biome manager.
    @Redirect(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/WorldOptions;seed()J"))
    private long serverResetHardcore$dimensionSeed(WorldOptions options) {
        Long seed = RotatingWorldManager.getRegisteredSeed(((ServerLevel) (Object) this).dimension());
        return seed == null ? options.seed() : seed;
    }

    @Inject(method = "getSeed", at = @At("HEAD"), cancellable = true)
    private void serverResetHardcore$getCustomSeed(CallbackInfoReturnable<Long> cir) {
        ServerLevel level = (ServerLevel) (Object) this;
        Long registeredSeed = RotatingWorldManager.getRegisteredSeed(level.dimension());
        if (registeredSeed != null) {
            cir.setReturnValue(registeredSeed);
        }
    }
}
