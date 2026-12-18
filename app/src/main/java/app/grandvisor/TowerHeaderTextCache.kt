package app.grandvisor

import java.util.Locale

/** Single panel owner. Weather history objects are immutable and retained
 * exactly until their next timestamp; clock formatting changes per second. */
internal class TowerHeaderTextCache {
    private var weatherOwner:WeatherReading?=null
    private var weatherLocale:Locale?=null
    private var weatherText:List<String>?=null
    private var clockSecond:Long?=null
    private var clockLocale:Locale?=null
    private var clockText:String?=null
    private var raceLap:Int?=null
    private var raceTotal:Int?=null
    private var raceText:String?=null

    fun weather(reading:WeatherReading?):List<String> {
        val locale=Locale.getDefault(Locale.Category.FORMAT)
        if(weatherOwner===reading&&weatherLocale==locale)weatherText?.let{return it}
        return formatTowerWeather(reading).also {
            weatherOwner=reading;weatherLocale=locale;weatherText=it
        }
    }
    fun clock(seconds:Long):String {
        val locale=Locale.getDefault(Locale.Category.FORMAT)
        if(clockSecond==seconds&&clockLocale==locale)clockText?.let{return it}
        return "%02d:%02d".format(seconds/60,seconds%60).also {
            clockSecond=seconds;clockLocale=locale;clockText=it
        }
    }
    fun raceCounter(lap:Int,total:Int?):String {
        if(raceLap==lap&&raceTotal==total)raceText?.let{return it}
        return "L$lap/${total?:"–"}".also {raceLap=lap;raceTotal=total;raceText=it}
    }
}
