package com.slowpixels.compactcast

import com.slowpixels.compactcast.ui.Opmls
import com.thelightphone.sdk.EntryPoint
import com.thelightphone.sdk.LightEntryPoint
import com.thelightphone.sdk.car.LightCarAppRegistry
import com.thelightphone.toolmanager.ClientLeafNode
import com.thelightphone.toolmanager.ClientToolManifest
import com.thelightphone.toolmanager.FileBrowserSpec

/**
 * What Light's Tool Manager shows of CompactCast in a browser on a computer: a Shows folder, to put an OPML file of
 * shows on the phone (Overcast and most podcast apps export one) or take CompactCast's own off it (Settings › About ›
 * Export shows). It can be included in the listener's own backups.
 */
@EntryPoint
object ToolEntryPoint : LightEntryPoint {
    init { LightCarAppRegistry.register(CompactCastCarApp) }

    override fun getToolManagerManifest() = ClientToolManifest(
        title = "CompactCast",
        roots = listOf(
            ClientLeafNode(
                FileBrowserSpec(
                    label = "Shows",
                    path = Opmls.FOLDER,
                    headerText = "Put an OPML file of your shows here (Overcast and most podcast apps can export one), then open " +
                        "Add a podcast in CompactCast to follow them. Settings › About › Export shows saves yours here.",
                ),
                canBeBackedUp = true,
            ),
        ),
    )
}
