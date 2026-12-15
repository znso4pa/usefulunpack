#!/usr/bin/env python3
"""Gate the Agent/translation UI refactor and its four-locale surface.

Host JVM tests cannot construct Android views, so this static gate pins the
invariants that regressions actually broke before:
  * the session state machine, panel and host stay separate files;
  * both hosts implement the same close/back contract;
  * history paging and the receipt copy action keep their entry points;
  * the new strings exist in all four locales.
"""
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
AGENT = ROOT / "app/src/main/java/com/usefulunpacker/agent"
LOCALES = ("values", "values-zh-rCN", "values-zh-rTW", "values-ja")
REQUIRED_STRINGS = (
    "agent_load_earlier", "agent_change_copy_path", "agent_change_copied",
    "translation_open_tab", "translation_tab", "translation_reader_edit",
    "translation_options", "translation_batch_title", "translation_memory_title",
    "translation_project_title", "engine_text_title", "engine_text_open_workbench",
    "plugins_title", "plugins_install", "plugins_enabled", "plugins_remove",
    "plugins_entry_dir", "format_group_plugin",
)
REQUIRED_FILES = (
    "AgentHost.kt", "AgentPanel.kt", "AgentSessionController.kt",
    "TranslationWorkspaceView.kt", "TranslationWorkbenchTab.kt",
    "TranslationSectionReader.kt", "TranslationDraft.kt", "TranslationStorage.kt",
)


def source_failures(agent: Path, locales=LOCALES, res: Path = ROOT / "app/src/main/res"):
    failures = []
    for name in REQUIRED_FILES:
        if not (agent / name).is_file():
            failures.append(f"agent/{name}: refactor file is missing")

    dialog = (agent / "AgentDialog.kt").read_text(encoding="utf-8") if (agent / "AgentDialog.kt").is_file() else ""
    if "val panel = AgentPanel(" not in dialog:
        failures.append("AgentDialog.kt: must build the surface through AgentPanel")
    if re.search(r"\bUuActionRow\(this\)|\bUuScrollView\(this\)\.apply\s*\{[^}]*addView\(conversation", dialog):
        failures.append("AgentDialog.kt: conversation layout must stay in AgentPanel")
    if "sessions.switchPlan(" not in dialog:
        failures.append("AgentDialog.kt: session switching must go through AgentSessionController.switchPlan")

    host = (agent / "AgentHost.kt").read_text(encoding="utf-8") if (agent / "AgentHost.kt").is_file() else ""
    for token in ("conversationIsRoot", "AgentDialogHost", "AgentTabHost", "fun install("):
        if token not in host:
            failures.append(f"AgentHost.kt: missing {token}")

    panel = (agent / "AgentPanel.kt").read_text(encoding="utf-8") if (agent / "AgentPanel.kt").is_file() else ""
    if "R.string.agent_load_earlier" not in panel or "fun setEarlier(" not in panel:
        failures.append("AgentPanel.kt: R.string.agent_load_earlier / setEarlier entry is missing")

    changes = (agent / "AgentChangesView.kt").read_text(encoding="utf-8") if (agent / "AgentChangesView.kt").is_file() else ""
    if "copyToClipboard" not in changes or "R.string.agent_change_copy_path" not in changes:
        failures.append("AgentChangesView.kt: receipt copy path action is missing")

    workbench = (agent / "TranslationWorkspaceView.kt").read_text(encoding="utf-8") if (agent / "TranslationWorkspaceView.kt").is_file() else ""
    for token in ("translationSourceEligible", "fun close()", "compactChrome", "fun backToTable("):
        if token not in workbench:
            failures.append(f"TranslationWorkspaceView.kt: missing {token}")
    tab = (agent / "TranslationWorkbenchTab.kt").read_text(encoding="utf-8") if (agent / "TranslationWorkbenchTab.kt").is_file() else ""
    for token in ("fun releaseInput()", "onBack", "onClose"):
        if token not in tab:
            failures.append(f"TranslationWorkbenchTab.kt: missing {token}")
    storage = (agent / "TranslationStorage.kt").read_text(encoding="utf-8") if (agent / "TranslationStorage.kt").is_file() else ""
    for token in ("claimVersion", "release(id: String, owner: Any, generation: Long)"):
        if token not in storage:
            failures.append(f"TranslationStorage.kt: missing {token}")

    for name in ("AgentPanel.kt", "TranslationWorkspaceView.kt", "TranslationReviewView.kt"):
        path = agent / name
        if not path.is_file():
            continue
        for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
            if line.lstrip().startswith(("//", "*")):
                continue
            if re.search(r"setTextSize\(\s*android\.util\.TypedValue\.COMPLEX_UNIT_(?:SP|PX)\s*,\s*\d+(?:\.\d+)?f?\s*\)", line):
                failures.append(f"agent/{name}:{number}: typography must use dimens/UuMetrics, not literals")

    for locale in locales:
        path = res / locale / "strings.xml"
        try:
            names = {element.get("name") for element in ET.parse(path).getroot() if element.tag == "string"}
        except (OSError, ET.ParseError):
            failures.append(f"{locale}: cannot read strings.xml")
            continue
        for key in REQUIRED_STRINGS:
            if key not in names:
                failures.append(f"{locale}: missing string/{key}")
    return failures


def self_test():
    import tempfile

    with tempfile.TemporaryDirectory(prefix="uu-agent-gate-") as temp:
        base = Path(temp)
        agent = base / "agent"
        agent.mkdir()
        for name, body in {
            "AgentHost.kt": "conversationIsRoot class AgentDialogHost class AgentTabHost fun install(",
            "AgentPanel.kt": "R.string.agent_load_earlier fun setEarlier(",
            "AgentSessionController.kt": "class AgentSessionController",
            "AgentDialog.kt": "val panel = AgentPanel( sessions.switchPlan(",
            "AgentChangesView.kt": "copyToClipboard R.string.agent_change_copy_path",
            "TranslationWorkspaceView.kt": "translationSourceEligible fun close() compactChrome fun backToTable( setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, R.dimen.text_lg)",
            "TranslationWorkbenchTab.kt": "fun releaseInput() onBack onClose",
            "TranslationSectionReader.kt": "class TranslationSectionReader",
            "TranslationDraft.kt": "class TranslationDraft",
            "TranslationStorage.kt": "claimVersion release(id: String, owner: Any, generation: Long)",
            "TranslationReviewView.kt": "",
        }.items():
            (agent / name).write_text(body, encoding="utf-8")
        res = base / "res"
        for locale in LOCALES:
            (res / locale).mkdir(parents=True)
            body = "".join(f'<string name="{name}">x</string>' for name in REQUIRED_STRINGS)
            (res / locale / "strings.xml").write_text(f"<resources>{body}</resources>", encoding="utf-8")
        assert source_failures(agent, res=res) == []

        (agent / "AgentPanel.kt").write_text("class X", encoding="utf-8")
        assert any("agent_load_earlier" in message for message in source_failures(agent, res=res))
        (agent / "AgentPanel.kt").write_text("R.string.agent_load_earlier fun setEarlier(", encoding="utf-8")
        (agent / "TranslationWorkspaceView.kt").write_text(
            "setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)", encoding="utf-8")
        assert any("typography" in message for message in source_failures(agent, res=res))
        (agent / "TranslationWorkspaceView.kt").write_text("", encoding="utf-8")
        (res / LOCALES[-1] / "strings.xml").write_text("<resources></resources>", encoding="utf-8")
        assert any("missing string/agent_load_earlier" in message for message in source_failures(agent, res=res))
    print("Agent/translation UI gate mutation cases: OK")


def main():
    if "--self-test" in sys.argv:
        self_test()
        return
    failures = source_failures(AGENT)
    if failures:
        raise SystemExit("\n".join(failures))
    print("Agent/translation UI refactor, paging, receipt and four-locale gate: OK")


if __name__ == "__main__":
    main()
