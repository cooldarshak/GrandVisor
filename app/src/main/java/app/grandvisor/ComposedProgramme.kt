package app.grandvisor

/** A selected commentary can come from a tile other than the physical
 * Media3 audio owner. Never toggle that owner's track off and back on when
 * reapplying the same selection during a camera edit. */
internal inline fun <T:Any,F:Any> applyComposedProgramme(
    tiles:Iterable<T>, programme:T, owner:F, audible:Boolean,
    select:(T,Boolean)->Unit, feed:(T)->F, setAudible:(F,Boolean)->Unit,
) {
    for (tile in tiles) {
        select(tile,tile === programme)
        val source=feed(tile)
        if (source !== owner) setAudible(source,false)
    }
    setAudible(owner,audible)
}
