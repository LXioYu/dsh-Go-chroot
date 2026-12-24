import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../phone/trace/phone_trace_page.dart';
import 'settings_widgets.dart';

/// Chroot is the only launch method: this section only explains it and links to
/// the phone-control activity trace.
class DirectEngineSettings extends ConsumerWidget {
  const DirectEngineSettings({super.key});

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final status = ref.watch(localRuntimeProvider).status;
    final l10n = context.l10n;
    final hint = !status.chrootEngineAvailable
        ? l10n.phoneChrootUnavailable
        : status.mode == EngineMode.safe
        ? l10n.phoneDirectSafeHint
        : l10n.phoneChrootHint;
    return SettingsSection(
      title: l10n.phoneDeveloperOptions,
      children: [
        SettingsTile(
          title: '${l10n.phoneControlTitle} · ${l10n.activityTraceTitle}',
          onTap: () => Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const PhoneTracePage())),
        ),
        SettingsTile(
          title: l10n.phoneChrootEngine,
          subtitle: hint,
        ),
      ],
    );
  }
}
