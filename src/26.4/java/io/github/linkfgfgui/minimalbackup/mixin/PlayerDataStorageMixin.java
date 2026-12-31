package io.github.linkfgfgui.minimalbackup.mixin;

import io.github.linkfgfgui.minimalbackup.engine.Log;
import io.github.linkfgfgui.minimalbackup.engine.Resolver;
import io.github.linkfgfgui.minimalbackup.server.BackupHooks;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.minecraft.world.level.storage.TagValueOutput;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Player data moved to {@link NameAndId} and {@link TagValueOutput} in 26.3. */
@Mixin(PlayerDataStorage.class)
public abstract class PlayerDataStorageMixin {
    private static final Logger LOGGER = LoggerFactory.getLogger("minimalbackup");

    @Shadow
    @Final
    private File playerDir;

    @Inject(method = "load(Lnet/minecraft/server/players/NameAndId;Ljava/lang/String;)Ljava/util/Optional;",
            at = @At("HEAD"), cancellable = true)
    private void minimalbackup$load(NameAndId nameAndId, String suffix,
            CallbackInfoReturnable<Optional<CompoundTag>> cir) {
        if (!".dat".equals(suffix)) {
            return;
        }
        File file = new File(playerDir, nameAndId.id() + ".dat");
        Resolver.Result result = BackupHooks.resolveFile(file.toPath());
        switch (result.kind()) {
            case PRESENT -> {
                try {
                    cir.setReturnValue(Optional.of(BackupHooks.tag(result)));
                } catch (IOException e) {
                    Log.LOGGER.error("cannot decode snapshot player data: {}", e.toString());
                }
            }
            case ABSENT -> cir.setReturnValue(Optional.empty());
            case PASSTHROUGH -> {
            }
        }
    }

    @Inject(method = "save(Lnet/minecraft/world/entity/player/Player;)V",
            at = @At("HEAD"), cancellable = true)
    private void minimalbackup$save(Player player, CallbackInfo ci) {
        if (BackupHooks.discardWrites()) {
            ci.cancel();
            return;
        }
        Path file = new File(playerDir, player.getStringUUID() + ".dat").toPath();
        try (ProblemReporter.ScopedCollector reporter =
                     new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
            TagValueOutput output = TagValueOutput.createWithContext(reporter,
                    player.registryAccess());
            player.saveWithoutId(output);
            BackupHooks.onFileWrite(file, output.buildResult(),
                    BackupHooks.compressedFileReader(file));
        }
    }
}
