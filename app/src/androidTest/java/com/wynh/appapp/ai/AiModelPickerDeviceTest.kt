package com.wynh.appapp.ai

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.GeneralLocation
import androidx.test.espresso.action.GeneralSwipeAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Swipe
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wynh.appapp.R
import com.wynh.appapp.SubappLibraryActivity
import com.wynh.appapp.ai.network.InferenceRepository
import com.wynh.appapp.ai.network.ModelChoice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AiModelPickerDeviceTest : AiDeviceFixture() {
    private val slugs = ("gemini-4-neon gemini-4-hydrogen gemma-4-26b-a4b-it gemma-4-31b-it gemini-flash-latest " +
        "gemini-flash-lite-latest gemini-pro-latest gemini-2.5-pro gemini-2.5-flash gemini-2.5-flash-lite " +
        "gemini-2.0-flash gemini-2.0-flash-lite gemma-3-27b-it gemma-3-12b-it gemma-3-4b-it aqa").split(" ")
    private lateinit var appId: String
    private val appScope get() = manager.forApp(appId)
    private var original: List<String>? = null

    @Before fun installCatalog() {
        appId = newApp("Picker App")
        original = appScope.allowedModels("chatgpt")
        appScope.setAllowedModels("chatgpt", null)
        useProvider(object : InferenceRepository by fake {
            override suspend fun models() = slugs.map { ModelChoice(it, it) }
        })
    }

    @After fun restoreSelection() = appScope.setAllowedModels("chatgpt", original)

    private fun tap(description: String) = onView(withContentDescription(description)).perform(click())

    private fun withPicker(block: () -> Unit) = ActivityScenario.launch(SubappLibraryActivity::class.java).use { scenario ->
        scenario.onActivity { AiModelPickerSheet.show(it, appScope, "chatgpt", "Gemini") }
        instrumentation.waitForIdleSync()
        SystemClock.sleep(600)
        block()
    }

    /** Saves the screen when run with -e screenshots true. */
    private fun shot(name: String) {
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("screenshots") != "true") return
        SystemClock.sleep(600)
        instrumentation.uiAutomation.executeShellCommand("screencap -p /data/local/tmp/picker-$name.png").close()
        SystemClock.sleep(1500)
    }

    @Test fun familyAddsAllItsModelsAndKeepsThemListed() = withPicker {
        onView(withText("Shown in this app")).check(doesNotExist())
        shot("empty")
        onView(withText("Gemma 4")).perform(click())
        onView(withText("gemma-4-31b-it")).perform(click())
        tap("Add all Gemini 4")
        shot("picked")
        // Each added model is in the picked card; the opened family still lists its own.
        onView(withContentDescription("Remove gemini-4-neon")).check(matches(isDisplayed()))
        onView(withContentDescription("Added")).check(matches(isDisplayed()))
        onView(withId(R.id.model_picker_save)).perform(click())
        assertEquals(listOf("gemma-4-31b-it", "gemini-4-neon", "gemini-4-hydrogen"), appScope.allowedModels("chatgpt"))
    }

    @Test fun draggingReordersPickedModels() = withPicker {
        tap("Add all Gemini 4")
        onView(withContentDescription("Drag to reorder gemini-4-hydrogen")).perform(
            GeneralSwipeAction(Swipe.SLOW, GeneralLocation.CENTER, { view ->
                GeneralLocation.CENTER.calculateCoordinates(view).also { it[1] -= view.height * 1.8f }
            }, Press.FINGER)
        )
        SystemClock.sleep(600)
        shot("dragged")
        onView(withId(R.id.model_picker_save)).perform(click())
        assertEquals(listOf("gemini-4-hydrogen", "gemini-4-neon"), appScope.allowedModels("chatgpt"))
    }

    @Test fun fullFamilyRemovesAllItsModels() = withPicker {
        tap("Add all Gemini 4")
        tap("Add all Gemma 4")
        tap("Remove all Gemini 4")
        onView(withId(R.id.model_picker_save)).perform(click())
        assertEquals(listOf("gemma-4-26b-a4b-it", "gemma-4-31b-it"), appScope.allowedModels("chatgpt"))
    }

    @Test fun familyAddsOnlySearchMatches() = withPicker {
        onView(withId(R.id.model_picker_search)).perform(click(), typeText("lite"))
        shot("search")
        tap("Add all Gemini 2.5")
        onView(withId(R.id.model_picker_search)).perform(closeSoftKeyboard())
        onView(withId(R.id.model_picker_save)).perform(click())
        assertEquals(listOf("gemini-2.5-flash-lite"), appScope.allowedModels("chatgpt"))
    }
}
