package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TowerHeaderTextCacheTest {
    @Test fun exactWeatherAndClockReusePreserveOriginalFormatting() {
        val first=WeatherReading(1.2,30.0,32.2,21.1,44.0,1012.0,false)
        val second=WeatherReading(1.2,30.0,33.2,21.1,44.0,1012.0,true)
        val cache=TowerHeaderTextCache()
        val a=cache.weather(first)
        assertEquals(formatTowerWeather(first),a)
        assertSame(a,cache.weather(first))
        assertNotEquals(a,cache.weather(second))
        assertEquals(formatTowerWeather(null),cache.weather(null))
        assertSame(cache.weather(null),cache.weather(null))
        val clock=cache.clock(61L)
        assertEquals("%02d:%02d".format(1L,1L),clock)
        assertSame(clock,cache.clock(61L))
        assertNotEquals(clock,cache.clock(62L))
        assertEquals("L1/–",cache.raceCounter(1,null))
        assertEquals("L1/58",cache.raceCounter(1,58))
    }
}
