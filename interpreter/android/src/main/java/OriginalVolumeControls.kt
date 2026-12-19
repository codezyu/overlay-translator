package app.interpreter.bili

import android.app.Activity
import android.content.SharedPreferences
import android.widget.*

fun Activity.bindOriginalVolume(playerPrefs:SharedPreferences,changed:(Double)->Unit) {
    val vol = findViewById<TextView>(R.id.volume_label)
    val down = findViewById<Button>(R.id.volume_down)
    val up = findViewById<Button>(R.id.volume_up)
    val bar = findViewById<SeekBar>(R.id.volume)
    val scale = OriginalVolumeScale
    var percent = playerPrefs.getInt("original-volume", 20).coerceIn(0, 100)
    fun showVolume(value: Int) {
        changed(value / 100.0)
        vol.text = "视频原声    $value%"
        if (android.os.Build.VERSION.SDK_INT >= 30) bar.stateDescription = "$value%"
        down.isEnabled = value > 0
        up.isEnabled = value < 100
    }
    bar.max = scale.MAX
    bar.progress = scale.position(percent)
    showVolume(percent)
    bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(s: SeekBar) {}
        override fun onStopTrackingTouch(s: SeekBar) {
            s.progress = scale.position(percent)
        }
        override fun onProgressChanged(s: SeekBar, i: Int, user: Boolean) {
            val next = scale.percent(i)
            if (next == percent) return
            percent = next
            showVolume(next)
            playerPrefs.edit().putInt("original-volume", next).apply()
        }
    })
    down.setOnClickListener { bar.progress = scale.position((percent - 1).coerceAtLeast(0)) }
    up.setOnClickListener { bar.progress = scale.position((percent + 1).coerceAtMost(100)) }
}
