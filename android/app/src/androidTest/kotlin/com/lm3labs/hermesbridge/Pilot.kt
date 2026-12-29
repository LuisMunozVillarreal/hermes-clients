package com.lm3labs.hermesbridge

import android.os.SystemClock
import android.view.View
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.Matcher
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Pilot {
    @Before
    fun launch() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.lm3labs.hermesbridge.ci")
        // The launcher forwards to the appropriate activity and immediately finishes.
        context.startActivity(checkNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)))
        await(R.id.open_workspace, isDisplayed(), 60_000L)
    }

    @Test
    fun bootstrap() {
        val token = requireNotNull(InstrumentationRegistry.getArguments().getString("token"))
        require(token.isNotBlank())
        await(R.id.btn_receiver_setup, isDisplayed(), 60_000L)
        onView(withId(R.id.btn_receiver_setup)).perform(scrollTo(), click())
        await(R.id.receiver_edit, withText(R.string.receiver_setup))
        onView(withId(R.id.receiver_edit)).perform(scrollTo(), click())
        onView(withId(R.id.edit_base_origin)).perform(scrollTo(), replaceText("https://10.0.2.2:8443"))
        onView(withId(R.id.edit_bearer_token)).perform(scrollTo(), replaceText(token), closeSoftKeyboard())
        onView(withId(R.id.btn_save)).perform(scrollTo(), click())
        assertResult(R.string.status_save_ok)
    }

    @Test
    fun connection() {
        onView(withId(R.id.nav_settings)).perform(click())
        onView(withId(R.id.open_receiver)).perform(scrollTo(), click())
        assertStored()
        onView(withId(R.id.btn_test)).perform(scrollTo(), click())
        assertResult(R.string.status_test_ok)
    }

    @Test
    fun failure() {
        onView(withId(R.id.open_workspace)).check(matches(withText("Conversations")))
        await(R.id.btn_receiver_setup, isDisplayed(), 60_000L)
        Assert.fail("PILOT_SENTINEL")
    }

    private fun assertResult(message: Int) {
        await(R.id.tv_settings_feedback, withText(message))
        onView(withId(R.id.tv_settings_feedback)).perform(scrollTo()).check(matches(isDisplayed()))
        assertStored()
    }

    private fun assertStored() {
        await(R.id.settings_receiver_saved, withText(containsString("Stored and encrypted")))
        onView(withId(R.id.settings_receiver_saved)).perform(scrollTo()).check(matches(isDisplayed()))
    }

    // Receiver IO is outside Espresso's idle tracking. Poll only assertions, never actions.
    private fun await(id: Int, expected: Matcher<View>, timeoutMs: Long = 30_000L) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val target = onView(withId(id))
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            target.check { view, _ -> ready = view != null && expected.matches(view) }
            if (ready) return
            SystemClock.sleep(100L)
        }
        target.check(matches(expected))
    }
}
