package dev.rusty.app

import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Rect
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Frigate section of the Cameras settings tab: the one place for the server address, its
 * sign-in, the restream's own login, and which of Frigate's cameras are on the wall. Adding a
 * camera is one switch; its name, streams and still all come from Frigate ([Frigate.edit]).
 *
 * "Connected" means [Frigate.KEY_URL] is set. The address is locked while connected, so a camera
 * can never be left pointing at a server this section no longer knows; changing servers is
 * Disconnect, then Connect.
 *
 * The camera list is only shown after a look at Frigate that also found the restream willing
 * ([check]), which runs on Connect and each time the section opens. [cameras] reads the panel's
 * list and [save] writes it back; the panel re-renders and calls [refresh].
 */
internal class FrigateSettingsSection(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val secrets: SecretStore,
    private val section: CollapsibleSection,
    private val header: View,
    body: View,
    private val cameras: () -> List<CameraRecord>,
    private val save: (List<CameraRecord>) -> Unit,
) {
    private val address = body.findViewById<EditText>(R.id.etFrigateAddress)
    private val user = body.findViewById<EditText>(R.id.etFrigateUser)
    private val pass = body.findViewById<EditText>(R.id.etFrigatePass)
    private val streamRow = body.findViewById<View>(R.id.rowFrigateStream)
    private val streamUser = body.findViewById<EditText>(R.id.etFrigateStreamUser)
    private val streamPass = body.findViewById<EditText>(R.id.etFrigateStreamPass)
    private val connect = body.findViewById<TextView>(R.id.btnFrigateConnect)
    private val disconnect = body.findViewById<TextView>(R.id.btnFrigateDisconnect)
    private val status = body.findViewById<TextView>(R.id.tvFrigateStatus)
    private val wallLabel = body.findViewById<View>(R.id.tvFrigateWallLabel)
    private val list = body.findViewById<LinearLayout>(R.id.frigateCameraList)

    /** Frigate's cameras as the last good [check] found them, each with its switch. */
    private var rows: List<Pair<FrigateCamera, SwitchMaterial>> = emptyList()
    private var checking: Job? = null
    private var checked = false
    private var disconnectArmed = false

    private fun base(): String? = prefs.getString(Frigate.KEY_URL, null)

    init {
        address.setText(base().orEmpty())
        user.setText(secrets.get(Frigate.KEY_USER).orEmpty())
        pass.setText(secrets.get(Frigate.KEY_PASS).orEmpty())
        streamUser.setText(secrets.get(Frigate.KEY_RTSP_USER).orEmpty())
        streamPass.setText(secrets.get(Frigate.KEY_RTSP_PASS).orEmpty())
        streamRow.isVisible = secrets.get(Frigate.KEY_RTSP_USER) != null
        connect.setOnClickListener { check() }
        disconnect.setOnClickListener { disconnect() }
        // Nothing is asked of Frigate until the section is actually opened.
        section.onExpanded = { if (base() != null && !checked) check() }
        refresh()
    }

    /** Opens the section and brings it into view: where "From Frigate" in the Add card lands. */
    fun open() {
        section.expanded = true
        header.requestFocus()
        header.post { header.requestRectangleOnScreen(Rect(0, 0, header.width, header.height * 6)) }
    }

    /** Repaints what follows from the saved state: the summary, the buttons, the switches. */
    fun refresh() {
        val base = base()
        section.setSummary(SectionSummary(Frigate.summary(base, cameras()), active = base != null))
        address.isEnabled = base == null
        connect.text = if (base == null) "Connect" else "Check connection"
        disconnect.isVisible = base != null
        wallLabel.isVisible = rows.isNotEmpty()
        // Setting a switch to what is already saved is a no-op in its listener (see showCameras).
        for ((cam, switch) in rows) switch.isChecked = Frigate.onWall(cam, cameras()) != null
    }

    private fun say(text: String, error: Boolean = false) {
        status.text = text
        status.isVisible = text.isNotEmpty()
        status.setTextColor(ContextCompat.getColor(activity, if (error) R.color.dot_red else R.color.muted_dim))
    }

    /**
     * Looks at Frigate with what the fields hold, and saves it as far as it worked: the address
     * and sign-in once Frigate lists its cameras, the stream login once the restream takes it.
     * Saving the sign-in before the stream is settled is deliberate: the next press then reuses
     * the open session instead of signing in again, which Frigate rate-limits.
     */
    private fun check() {
        if (checking?.isActive == true) return
        disconnectArmed = false
        val saved = base()
        val candidates = if (saved != null) listOf(saved) else Frigate.baseCandidates(address.text.toString())
        if (candidates.isEmpty()) {
            say("Enter your Frigate address, like frigate.local or http://192.168.1.5:5000", error = true)
            return
        }
        val login = user.text.toString().trim().takeIf { it.isNotEmpty() }?.let { it to pass.text.toString() }
        val streamLogin = streamUser.text.toString().trim()
            .takeIf { it.isNotEmpty() && streamRow.isVisible }?.let { it to streamPass.text.toString() }
        val session = FrigateSession.of(activity)
        // The open session only speaks for the login it was opened with: an edited sign-in is tried for real.
        val storedLogin = secrets.get(Frigate.KEY_USER)?.let { it to secrets.get(Frigate.KEY_PASS).orEmpty() }
        val known = if (saved != null && login == storedLogin) session.cookie()?.let { saved to it } else null
        say("Checking…")
        checking = scope.launch {
            val result = withContext(Dispatchers.IO) { Frigate.lookup(UrlConnectionFrigateHttp(), candidates, login, known) }
            when (result) {
                is FrigateLookup.Cameras -> {
                    prefs.edit().putString(Frigate.KEY_URL, result.base).apply()
                    address.setText(result.base)
                    if (login != null) {
                        secrets.put(Frigate.KEY_USER, login.first)
                        secrets.put(Frigate.KEY_PASS, login.second)
                    } else {
                        secrets.remove(Frigate.KEY_USER)
                        secrets.remove(Frigate.KEY_PASS)
                    }
                    session.adopt(result.base, result.cookie)
                    checked = true
                    // One restream speaks for all of them: they share go2rtc and its login.
                    val probe = result.cameras.firstNotNullOfOrNull { it.rtspUrl }
                    val failure = if (probe == null) null else withContext(Dispatchers.IO) {
                        (RtspParamSetFetcher().fetch(probe, streamLogin?.first, streamLogin?.second) as? RtspParamSetFetcher.Result.Failed)?.reason
                    }
                    when (Frigate.streamAnswer(failure)) {
                        Frigate.StreamAnswer.OK -> {
                            if (streamLogin != null) {
                                secrets.put(Frigate.KEY_RTSP_USER, streamLogin.first)
                                secrets.put(Frigate.KEY_RTSP_PASS, streamLogin.second)
                            } else {
                                secrets.remove(Frigate.KEY_RTSP_USER)
                                secrets.remove(Frigate.KEY_RTSP_PASS)
                            }
                            Frigate.shareStreamLogin(result.base, cameras(), secrets)
                            showCameras(result.cameras)
                            val count = result.cameras.size
                            say(if (count == 0) "Connected. Frigate has no cameras switched on" else "Connected · $count camera${if (count == 1) "" else "s"} in Frigate")
                        }
                        Frigate.StreamAnswer.NEEDS_LOGIN -> {
                            showCameras(emptyList())
                            streamRow.isVisible = true
                            say(
                                if (streamLogin != null) "Wrong username or password for Frigate's streams"
                                else "Signed in. Now enter the login of Frigate's streams and check again",
                                error = true,
                            )
                        }
                        Frigate.StreamAnswer.UNREACHABLE -> {
                            showCameras(emptyList())
                            say("Signed in, but Frigate's streams did not answer. This device must reach port 8554 on it", error = true)
                        }
                    }
                }
                FrigateLookup.NeedsLogin -> say("Frigate asks for a sign-in. Enter its username and password", error = true)
                FrigateLookup.WrongLogin -> say("Wrong username or password for Frigate", error = true)
                FrigateLookup.Refused -> say("That server turned this device away. It may only allow some networks", error = true)
                FrigateLookup.NotFrigate -> say("That address answered, but not like Frigate", error = true)
                FrigateLookup.NoAnswer -> say("Nothing answered at that address", error = true)
            }
            refresh()
        }
    }

    private fun showCameras(found: List<FrigateCamera>) {
        list.removeAllViews()
        rows = found.map { cam ->
            val row = activity.layoutInflater.inflate(R.layout.view_frigate_camera_row, list, false)
            row.findViewById<TextView>(R.id.tvFrigateRowName).text = cam.name
            val switch = row.findViewById<SwitchMaterial>(R.id.switchFrigateRow)
            if (cam.rtspUrl == null) {
                row.findViewById<View>(R.id.tvFrigateRowNote).isVisible = true
                switch.isEnabled = false
                row.isClickable = false
                row.isFocusable = false
            } else {
                row.setOnClickListener { switch.toggle() }
            }
            switch.setOnCheckedChangeListener { _, on ->
                val base = base()
                val there = Frigate.onWall(cam, cameras())
                // Also what makes refresh()'s own isChecked calls harmless.
                if (base == null || on == (there != null)) return@setOnCheckedChangeListener
                val next = if (there != null) {
                    Frigate.takeOffWall(listOf(there), cameras(), secrets)
                } else {
                    val edit = Frigate.edit(cam) ?: return@setOnCheckedChangeListener
                    CameraSettingsModel.applyEdit(cameras(), edit).cameras.also { Frigate.shareStreamLogin(base, it, secrets) }
                }
                save(next)
            }
            list.addView(row)
            cam to switch
        }
    }

    /** Two presses: it takes Frigate's cameras off the wall and forgets logins that are a chore
     *  to type again on a wall panel. */
    private fun disconnect() {
        val base = base() ?: return
        if (!disconnectArmed) {
            disconnectArmed = true
            val count = Frigate.owned(base, cameras()).size
            val wall = if (count == 0) "" else "takes $count camera${if (count == 1) "" else "s"} off the wall and "
            say("Disconnecting ${wall}forgets the logins. Press Disconnect again to go ahead")
            return
        }
        disconnectArmed = false
        checking?.cancel()
        checked = false
        val left = Frigate.takeOffWall(Frigate.owned(base, cameras()), cameras(), secrets)
        Frigate.forgetLogins(secrets)
        prefs.edit().remove(Frigate.KEY_URL).apply()
        listOf(user, pass, streamUser, streamPass).forEach { it.setText("") }
        streamRow.isVisible = false
        showCameras(emptyList())
        say("")
        save(left)
    }
}
