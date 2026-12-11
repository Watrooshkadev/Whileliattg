#!/usr/bin/env python3
from pathlib import Path

p = Path("app/src/main/java/ru/netstatus/app/MainActivity.kt")
s = p.read_text(encoding="utf-8")
patches = [
("""CheckLog.append(ctx, LogEntry(now, Verdict.NO_INTERNET, net, "", CheckSource.WIDGET))""",
 """CheckLog.append(ctx, LogEntry(now, Verdict.NO_INTERNET, net, "", CheckSource.WIDGET))
            TelegramStatusNotifier.onResult(ctx, Verdict.NO_INTERNET, net, CheckSource.WIDGET)"""),
("""CheckLog.append(ctx, LogEntry(now, verdict, net, operator, CheckSource.WIDGET, test.kbits, ref.kbits))""",
 """CheckLog.append(ctx, LogEntry(now, verdict, net, operator, CheckSource.WIDGET, test.kbits, ref.kbits))
        TelegramStatusNotifier.onResult(ctx, verdict, net, CheckSource.WIDGET)"""),
("""val verdict = Hysteresis.settle(prefs, fresh)
        if (prev != null && prev != verdict.name) {""",
 """val verdict = Hysteresis.settle(prefs, fresh)
        TelegramStatusNotifier.onResult(ctx, verdict, net, CheckSource.BACKGROUND)
        if (prev != null && prev != verdict.name) {"""),
("""withContext(Dispatchers.IO) { CheckLog.append(context, entry) }
                    }
                    state = ScanState(""",
 """withContext(Dispatchers.IO) { CheckLog.append(context, entry) }
                        TelegramStatusNotifier.onResult(context, Verdict.NO_INTERNET, net, CheckSource.MANUAL)
                    }
                    state = ScanState("""),
("""withContext(Dispatchers.IO) { CheckLog.append(context, entry) }
                }

                state = state.copy(""",
 """withContext(Dispatchers.IO) { CheckLog.append(context, entry) }
                    TelegramStatusNotifier.onResult(context, verdict, net, CheckSource.MANUAL)
                }

                state = state.copy("""),
("""item {
                EditableGroup(
                    "Белый список (эталон доступности)", lists.first,""",
 """item { TelegramSettingsCard() }
            item {
                EditableGroup(
                    "Белый список (эталон доступности)", lists.first,""")
]
for old, new in patches:
    if old not in s:
        raise SystemExit("Patch anchor not found: " + old[:100])
    s = s.replace(old, new, 1)
p.write_text(s, encoding="utf-8")
print("Patched MainActivity.kt with Telegram hooks and settings card.")
