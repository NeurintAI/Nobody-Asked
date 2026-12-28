package ai.neurint.agent.tools

import android.content.Context
import ai.neurint.agent.data.ChatFiles
import ai.neurint.agent.data.Settings

/** All tools there are. */
class Toolbox(private val context: Context, private val files: ChatFiles, private val settings: () -> Settings, onScreen: () -> Boolean) {
  private val phone = PhoneTools(context, onScreen).all
  fun of(settings: Settings, chat: String): List<Tool> =
    listOf(SearchTool(settings.web), PageTool()) + FileTools(context, files.workspace(chat)) { this.settings().folders }.all + phone
}
