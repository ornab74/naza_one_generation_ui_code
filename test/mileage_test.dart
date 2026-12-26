import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:naza_cam/main.dart';

void main() {
  test('tracking defaults off and the camera link is explicit', () {
    final previous = Settings.fromJson({'gps': false});
    expect(previous.gps, isFalse);
    expect(previous.mileage.mode, 'manual');
    const prefs = MileagePrefs(mode: 'camera', platform: 'DoorDash', startMonth: 4);
    final saved = previous.patch({'mileage': prefs.toJson()});
    final restored = Settings.fromJson(saved.toJson());
    expect(restored.gps, isTrue);
    expect(restored.mileage.platform, 'DoorDash');
    expect(restored.mileage.bound(2026), '2026-04-01');
    expect(const Settings(mileage: MileagePrefs(mode: 'launch')).gps, isFalse);
  });

  test('day, year, review and lifetime totals split midnight shifts once', () {
    final state = MileageState()
      ..trips = [
        {'id': 'a', 'category': 'Business', 'daily': {'2025-12-31': 500, '2026-01-01': 700}},
        {'id': 'b', 'category': 'Personal', 'daily': {'2026-01-02': 1100}},
        {'id': 'c', 'category': 'Review', 'daily': {'2026-01-01': 300}},
      ]
      ..live = {'id': 'd', 'active': true, 'paused': true, 'daily': {'2026-01-02': 400}};
    final totals = MileageTotals(state, const MileagePrefs(), DateTime(2026, 1, 2));
    expect(totals.today, 1500);
    expect(totals.total, 2500);
    expect(totals.lifetime, 3000);
    expect(totals.business, 700);
    expect(totals.review, 700);
    expect(totals.running, {'2026-01-01': 1000.0, '2026-01-02': 2500.0});
    expect(state.signal, 'Paused');
    state.year = 2025;
    final last = MileageTotals(state, const MileagePrefs(), DateTime(2026, 1, 2));
    expect(last.total, 500);
    expect(last.today, 1500);
    expect(last.lifetime, 3000);
  });

  test('an April period starts on April 1 and includes the following March', () {
    const prefs = MileagePrefs(startMonth: 4);
    final state = MileageState()..trips = [
      {'id': 'a', 'daily': {'2025-03-31': 100, '2025-04-01': 250, '2026-03-31': 300}},
    ];
    final totals = MileageTotals(state, prefs, DateTime(2026, 3, 31));
    expect(totals.year, 2025);
    expect(totals.total, 550);
    expect(totals.lifetime, 650);
    expect(prefs.yearFor(DateTime(2026, 4)), 2026);
    expect(milesText(1609.344), '1.00 mi');
  });

  test('a live trip cannot double-count a reloaded checkpoint', () {
    final state = MileageState()
      ..trips = [{'id': 'a', 'daily': {'2026-12-26': 1000}}]
      ..live = {'id': 'a', 'active': true, 'daily': {'2026-12-26': 1400}};
    final totals = MileageTotals(state, const MileagePrefs(), DateTime(2026, 12, 26));
    expect(totals.lifetime, 1400);
    expect(totals.business, 0);
    expect(totals.today, 1400);
  });

  testWidgets('the landscape mileage screen shows controls and the daily log', (tester) async {
    final controller = DriveController();
    addTearDown(controller.dispose);
    await tester.pumpWidget(MaterialApp(home: Scaffold(body: MileagePage(controller: controller))));
    expect(find.text('Start trip'), findsOneWidget);
    await tester.drag(find.byType(ListView), const Offset(0, -600));
    await tester.pumpAndSettle();
    expect(find.text('Daily log'), findsOneWidget);
    expect(find.text('Share all years CSV'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });
}
