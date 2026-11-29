package com.derricklee.ankidict

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Standalone User Dictionary screen (retained alongside `MainActivity`'s 辞書 -> ユーザー事典
 * sub-tab; both delegate to [UserDictionaryController]).
 */
class UserDictionaryActivity : AppCompatActivity() {

    private lateinit var miningRepository: MiningRepository
    private lateinit var controller: UserDictionaryController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        miningRepository = MiningRepository(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()
                val i = insets.getInsets(bars)
                v.setPadding(24 + i.left, 24 + i.top, 24 + i.right, 24 + i.bottom)
                insets
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = getString(R.string.user_dictionary_title)
            textSize = 20f
            setPadding(8, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val addButton = MaterialButton(this, null, com.google.android.material.R.style.Widget_Material3_Button_OutlinedButton).apply {
            text = getString(R.string.user_word_add)
        }
        header.addView(addButton)
        root.addView(header)

        val statusView = TextView(this).apply {
            text = getString(R.string.user_word_reparsing)
            textSize = 13f
            setPadding(8, 8, 8, 4)
            visibility = View.GONE
        }
        root.addView(statusView)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 16, 0, 16)
        }
        scroll.addView(listContainer)
        root.addView(scroll)
        setContentView(root)

        controller = UserDictionaryController(
            activity = this,
            miningRepository = miningRepository,
            listContainer = listContainer,
            addButton = addButton,
            statusView = statusView,
            undoAnchor = listContainer,
        )
        addButton.setOnClickListener { controller.showEntryDialog(null) }
        controller.loadEntries()
    }

    override fun onResume() {
        super.onResume()
        controller.loadEntries()
        UndoUi.maybeShow(findViewById(android.R.id.content), miningRepository) {
            controller.loadEntries()
        }
    }

    override fun onDestroy() {
        miningRepository.close()
        super.onDestroy()
    }

    companion object {
        fun newIntent(context: Context): Intent =
            Intent(context, UserDictionaryActivity::class.java)
    }
}
