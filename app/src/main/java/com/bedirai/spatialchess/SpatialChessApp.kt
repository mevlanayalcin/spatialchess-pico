package com.bedirai.spatialchess

import android.app.Application
import com.pico.spatial.ui.foundation.dsl.launch

class SpatialChessApp : Application() {
    override fun onCreate() {
        super.onCreate()
        launch(::spatialChessMainApp)
    }
}
