package me.mapacheee.extendedhorizons.view;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;
import net.minecraft.network.protocol.common.ServerboundClientInformationPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket;

/**
 * Rewrites the initial chunkRadius in ClientboundLoginPacket during the Configuration->Play
 * transition and guards against Paper's immediate SetChunkCacheRadiusPacket until ChunkStream
 * attaches and removes this handler.
 */
final class LoginRadiusHandler extends ChannelDuplexHandler {

  static final String NAME = "extendedhorizons_login_radius";
  static final AttributeKey<Integer> INITIAL_RADIUS = AttributeKey.valueOf("extendedhorizons.initialRadius");
  private static final int MAX_BEDROCK_SAFE_RADIUS = 96;

  private final int configuredDistance;
  private int clientViewDistance = MAX_BEDROCK_SAFE_RADIUS;
  private int appliedRadius = -1;

  LoginRadiusHandler(int configuredDistance) {
    this.configuredDistance = Math.min(MAX_BEDROCK_SAFE_RADIUS, Math.max(2, configuredDistance));
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
    if (message instanceof ServerboundClientInformationPacket info) {
      int reported = info.information().viewDistance();
      if (reported >= 2) {
        this.clientViewDistance = Math.min(MAX_BEDROCK_SAFE_RADIUS, reported);
      }
    }
    super.channelRead(ctx, message);
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
    if (message instanceof ClientboundLoginPacket login) {
      int target = Math.min(this.configuredDistance, this.clientViewDistance);
      if (target > login.chunkRadius()) {
        message = new ClientboundLoginPacket(
          login.playerId(),
          login.hardcore(),
          login.levels(),
          login.maxPlayers(),
          target,
          login.simulationDistance(),
          login.reducedDebugInfo(),
          login.showDeathScreen(),
          login.doLimitedCrafting(),
          login.commonPlayerSpawnInfo(),
          login.onlineMode(),
          login.enforcesSecureChat()
        );
        this.appliedRadius = target;
        ctx.channel().attr(INITIAL_RADIUS).set(target);
      }
    } else if (this.appliedRadius > 0 && message instanceof ClientboundSetChunkCacheRadiusPacket radius
      && radius.getRadius() < this.appliedRadius) {
      promise.trySuccess();
      return;
    }
    super.write(ctx, message, promise);
  }
}
