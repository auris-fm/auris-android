package au.com.shiftyjelly.pocketcasts.voicecontrol.upload.queue

/**
 * The single route check a kept recording must pass (the wake-only sharing rules Collection: "the platform does
 * not identify the route as a car, mapped per platform").
 *
 * Android's route mapping (docs/specs/arch/android.md) classifies routes as Headset, Speaker,
 * BluetoothA2dpOnly and Unknown — it never identifies a car, so today every route this app can
 * observe passes. The check is kept as ONE predicate so a later ruling (counsel's v4: share only
 * from routes positively identified as headphones or earbuds) flips in one place.
 */
object RouteShareRule {

    /** The route class a car is identified as, if the platform ever identifies one. */
    const val CAR_ROUTE_CLASS = "Car"

    fun isShareable(routeClass: String): Boolean = routeClass != CAR_ROUTE_CLASS
}
