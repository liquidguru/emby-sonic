package guru.liquid.embysonic.wear

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders.Clickable
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textButton
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * One swipe from the watch face: carry on listening, or open liquidWave. It holds
 * no music state of its own, so it never has anything stale to show.
 */
class LiquidTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> {
        val layout = materialScope(this, requestParams.deviceConfiguration) {
            primaryLayout(
                titleSlot = { text("liquidWave".layoutString) },
                mainSlot = {
                    LayoutElementBuilders.Column.Builder()
                        .setWidth(expand())
                        .setHeight(expand())
                        .addContent(
                            textButton(
                                onClick = open(continueListening = true),
                                labelContent = { text("Continue".layoutString) },
                                width = expand(),
                                height = expand(),
                            ),
                        )
                        .addContent(
                            LayoutElementBuilders.Spacer.Builder()
                                .setHeight(androidx.wear.protolayout.DimensionBuilders.dp(4f))
                                .build(),
                        )
                        .addContent(
                            textButton(
                                onClick = open(continueListening = false),
                                labelContent = { text("Browse".layoutString) },
                                width = expand(),
                                height = expand(),
                            ),
                        )
                        .build()
                },
            )
        }
        return Futures.immediateFuture(
            TileBuilders.Tile.Builder()
                .setResourcesVersion(RESOURCES)
                .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout))
                .build(),
        )
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> = Futures.immediateFuture(
        ResourceBuilders.Resources.Builder().setVersion(RESOURCES).build(),
    )

    private fun open(continueListening: Boolean): Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName(packageName)
            .setClassName(MainActivity::class.java.name)
        if (continueListening) {
            activity.addKeyToExtraMapping(
                MainActivity.EXTRA_CONTINUE,
                ActionBuilders.AndroidBooleanExtra.Builder().setValue(true).build(),
            )
        }
        return Clickable.Builder()
            .setId(if (continueListening) "continue" else "browse")
            .setOnClick(ActionBuilders.LaunchAction.Builder().setAndroidActivity(activity.build()).build())
            .build()
    }

    private companion object {
        const val RESOURCES = "1"
    }
}
