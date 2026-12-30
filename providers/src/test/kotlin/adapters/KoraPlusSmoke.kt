package adapters

import app.anashot.api.WindowUtc
import java.util.Calendar

object KoraPlusSmoke {
    @JvmStatic fun main(args: Array<String>) {
        val date = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = date.timeInMillis
        date.add(Calendar.DAY_OF_MONTH, 1)
        val provider = KoraPlus()
        provider.selfTest()
        val games = provider.listMatches(WindowUtc(start, date.timeInMillis))
        println("KoraPlus: ${games.groupingBy { it.status }.eachCount()}, watch links: ${games.count { it.hasStream }}")
    }
}
