package com.thelightphone.sdk.car

/** Delivers both coordinate spaces while preserving old handlers' callback. */
internal fun dispatchMapViewport(
    handler: LightCarAppHandler,
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    mapLeft: Float,
    mapTop: Float,
    mapRight: Float,
    mapBottom: Float,
) {
    handler.onMapViewport(left, top, right, bottom, mapLeft, mapTop, mapRight, mapBottom)
}
