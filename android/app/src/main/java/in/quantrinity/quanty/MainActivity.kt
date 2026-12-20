package `in`.quantrinity.quanty

import android.os.Bundle
import androidx.activity.EdgeToEdge
import com.getcapacitor.BridgeActivity

class MainActivity : BridgeActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        registerPlugin(QuantyControlPlugin::class.java)
        super.onCreate(savedInstanceState)
        EdgeToEdge.enable(this)
    }
}
