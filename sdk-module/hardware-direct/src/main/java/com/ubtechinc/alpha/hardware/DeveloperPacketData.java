package com.ubtechinc.alpha.hardware;

import java.io.ByteArrayOutputStream;

/**
 * 2026-09: 由 sdk-module/ubtechalpha2robot 的 DeveloperPacketData 搬入（脫離
 * Alpha2OpenSdk 的一部分）。用於建構序列指令幀 payload 的小型
 * 僅附加緩衝區。
 *
 * <p>多位元組值以大端序寫入（高位元組在前），這是
 * 機器人胸板／頭部微控制器預期的位元組順序。初始容量參數只是
 * 一個提示；緩衝區會視需要增長。
 *
 * <p>註：原版的 putBytes(byte[]) 從無 caller，已刪除。
 */
public class DeveloperPacketData {
   private final ByteArrayOutputStream buffer;

   public DeveloperPacketData(int initialCapacity) {
      this.buffer = new ByteArrayOutputStream(Math.max(initialCapacity, 0));
   }

   /** 附加單一位元組。 */
   public void putByte(byte value) {
      this.buffer.write(value & 0xFF);
   }

   /** 附加 16 位元值，高位元組在前（大端序）。 */
   public void putShort_(short value) {
      this.buffer.write((value >> 8) & 0xFF);
      this.buffer.write(value & 0xFF);
   }

   /** 到目前為止寫入的位元組。 */
   public byte[] getBuffer() {
      return this.buffer.toByteArray();
   }
}
