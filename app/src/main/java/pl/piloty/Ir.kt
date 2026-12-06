package pl.piloty

import android.content.Context
import android.hardware.ConsumerIrManager

/** Podczerwień (tylko telefony z nadajnikiem IR). Protokół Samsung32, 38 kHz. */
object Ir {
    private fun mgr(ctx: Context) = ctx.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

    fun has(ctx: Context): Boolean = try { mgr(ctx)?.hasIrEmitter() == true } catch (e: Exception) { false }

    fun samsungPower(ctx: Context): Boolean {
        val ir = mgr(ctx) ?: return false
        if (!ir.hasIrEmitter()) return false
        val bytes = intArrayOf(0x07, 0x07, 0x02, 0xFD) // adres, adres, komenda, ~komenda (LSB first)
        val p = ArrayList<Int>()
        p.add(4500); p.add(4500)
        for (b in bytes) for (i in 0 until 8) {
            p.add(560)
            p.add(if (((b shr i) and 1) == 1) 1690 else 560)
        }
        p.add(560)
        return try { ir.transmit(38000, p.toIntArray()); true } catch (e: Exception) { false }
    }
}
