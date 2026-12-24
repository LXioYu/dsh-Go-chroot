import 'package:dsh_app/l10n/l10n.dart';
import 'package:dsh_app/runtime/runtime_bridge.dart';
import 'package:dsh_app/runtime/runtime_state.dart';
import 'package:dsh_app/ui/settings/direct_engine_settings.dart';
import 'package:dsh_app/ui/settings/settings_widgets.dart';
import 'package:dsh_app/ui/theme/theme.dart';
import 'package:flutter/material.dart';
import 'package:flutter_localizations/flutter_localizations.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter_test/flutter_test.dart';

import '../support/test_fonts.dart';

class _Runtime extends LocalRuntimeController {
  _Runtime(this.initial);
  final RuntimeStatus initial;
  @override
  LocalRuntimeState build() => LocalRuntimeState(status: initial, loaded: true);
  void update(RuntimeStatus next) => state = state.copyWith(status: next);
}

class _Bridge extends RuntimeBridge {}

void main() {
  Future<void> show(
    WidgetTester tester,
    _Runtime runtime, {
    Locale locale = AppLocale.zhCN,
    double scale = 1,
  }) async {
    tester.view.physicalSize = const Size(320, 800);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      ProviderScope(
        overrides: [localRuntimeProvider.overrideWith(() => runtime), runtimeBridgeProvider.overrideWithValue(_Bridge())],
        child: MaterialApp(
          theme: withTestFonts(buildLightTheme()),
          locale: locale,
          supportedLocales: AppLocale.supported,
          localizationsDelegates: const [L10n.delegate, ...GlobalMaterialLocalizations.delegates],
          builder: (context, child) => MediaQuery(
            data: MediaQuery.of(context).copyWith(textScaler: TextScaler.linear(scale)),
            child: child!,
          ),
          home: const Scaffold(body: SingleChildScrollView(child: DirectEngineSettings())),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  SettingsTile chrootTile(WidgetTester tester) =>
      tester.widget<SettingsTile>(find.ancestor(of: find.text(lookupL10n(AppLocale.zhCN).phoneChrootEngine), matching: find.byType(SettingsTile)).first);

  testWidgets('an unsupported device says chroot launch is unavailable', (tester) async {
    await show(tester, _Runtime(const RuntimeStatus(phase: RuntimePhase.installed)));
    final l10n = lookupL10n(AppLocale.zhCN);
    expect(chrootTile(tester).subtitle, l10n.phoneChrootUnavailable);
  });

  testWidgets('a supported device explains chroot launch, and safe mode says it also uses chroot', (tester) async {
    final runtime = _Runtime(const RuntimeStatus(phase: RuntimePhase.running, chrootEngineAvailable: true, chrootEngineActive: true));
    await show(tester, runtime);
    final l10n = lookupL10n(AppLocale.zhCN);
    expect(chrootTile(tester).subtitle, l10n.phoneChrootHint);
    runtime.update(
      const RuntimeStatus(phase: RuntimePhase.running, mode: EngineMode.safe, chrootEngineAvailable: true, chrootEngineActive: true),
    );
    await tester.pumpAndSettle();
    expect(chrootTile(tester).subtitle, l10n.phoneDirectSafeHint);
    expect(tester.takeException(), isNull);
  });

  for (final locale in AppLocale.supported) {
    testWidgets('the chroot hint fits at 200% text in ${locale.languageCode}', (tester) async {
      await show(
        tester,
        _Runtime(const RuntimeStatus(phase: RuntimePhase.installed, chrootEngineAvailable: true)),
        locale: locale,
        scale: 2,
      );
      expect(find.text(lookupL10n(locale).phoneChrootHint), findsOneWidget);
      expect(tester.takeException(), isNull);
    });
  }
}
