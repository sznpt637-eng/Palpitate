package cn.seventzs.agent

import android.content.Intent
import android.content.ComponentName
import android.content.IntentFilter
import android.provider.AlarmClock
import androidx.lifecycle.ViewModelProvider
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "zh-rCN")
class AndroidHostTest {
    @Test fun visibleLauncherIsRecheckedAndDeniedPackageCannotLaunch() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            val host=ctrl.get()
            val pm=shadowOf(host.packageManager)
            val component=ComponentName("com.example.city","com.example.city.Maps")
            pm.addActivityIfNotPresent(component).apply {
                enabled=true
                exported=true
                applicationInfo.enabled=true
                nonLocalizedLabel="城市地图"
            }
            pm.addIntentFilterForActivity(component,IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            })
            val item=AppCatalog.scan(host.packageManager,host.packageName).single { it.pkg==component.packageName }
            assertThrows(IllegalStateException::class.java) { AppCatalog.launch(host,item,setOf(item.pkg),true) }
            assertThrows(IllegalStateException::class.java) { AppCatalog.launch(host,item.copy(activity="unknown"),emptySet(),true) }
            assertNull(shadowOf(host).nextStartedActivity)
            AppCatalog.launch(host,item,emptySet(),true)
            val intent=shadowOf(host).nextStartedActivity
            assertEquals(Intent.ACTION_MAIN,intent.action)
            assertEquals(component,intent.component)
        }
    }

    @Test fun visionTestCardIsGeneratedAsPng() {
        val png=Vision.sample()
        assertArrayEquals(byteArrayOf(-119,80,78,71,13,10,26,10),png.copyOf(8))
    }

    @Test fun freshInstallStartsWithNoSecretAndNoIntents() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            val screen = ctrl.get()
            val owner = ViewModelProvider(screen)[AgentViewModel::class.java]
            assertEquals("cn.seventzs.agent",screen.packageName)
            assertTrue(owner.agent.config.token.isEmpty())
            assertNull(shadowOf(screen).nextStartedActivity)
            assertNotNull(screen.window.decorView)
        }
    }

    @Test fun clockIntentUsesCorrectHourAndMinute() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            val screen = ctrl.get()
            val owner = ViewModelProvider(screen)[AgentViewModel::class.java]
            owner.requestClock(LocalTime.of(6,30))
            val intent = shadowOf(screen).nextStartedActivity
            assertEquals(AlarmClock.ACTION_SET_ALARM,intent.action)
            assertEquals(6,intent.getIntExtra(AlarmClock.EXTRA_HOUR,-1))
            assertEquals(30,intent.getIntExtra(AlarmClock.EXTRA_MINUTES,-1))
            assertFalse(intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI,true))
            assertNull(shadowOf(screen).nextStartedActivity)
        }
    }

    @Test fun foregroundGuardBlocksBackgroundLaunch() {
        val owner = AgentViewModel(RuntimeEnvironment.getApplication())
        assertThrows(Problem::class.java) { owner.requestDouyin() }
        assertThrows(IllegalArgumentException::class.java) { owner.requestClock(LocalTime.NOON) }
    }

    @Test fun installedAppHasExplicitLaunchTarget() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { ctrl ->
            val screen = ctrl.get()
            val owner = ViewModelProvider(screen)[AgentViewModel::class.java]
            val pkg = "com.ss.android.ugc.aweme"
            val pm = shadowOf(screen.packageManager)
            val activity = ComponentName(pkg, "$pkg.LaunchActivity")
            pm.addActivityIfNotPresent(activity).exported = true
            pm.addIntentFilterForActivity(activity, IntentFilter(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            })
            owner.requestDouyin()
            assertEquals(pkg,shadowOf(screen).nextStartedActivity.component?.packageName)
        }
    }
}
