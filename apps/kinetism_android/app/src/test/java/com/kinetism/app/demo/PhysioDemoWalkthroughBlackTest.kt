package com.kinetism.app.demo

import org.robolectric.annotation.Config

/** The same demonstration on a dark phone (screenshots end in `-black`). */
@Config(sdk = [36], qualifiers = "w411dp-h891dp-night-xxhdpi")
class PhysioDemoWalkthroughBlackTest : PhysioDemoWalkthroughTest() {
    override val suffix = "-black"
}
