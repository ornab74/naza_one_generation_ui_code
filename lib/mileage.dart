part of 'main.dart';

const mileageModes = {
  'manual': 'Manual start',
  'camera': 'Start and stop with recording',
  'launch': 'Start when Naza Cam opens',
};
const deliveryApps = ['DoorDash', 'Uber Eats', 'Other'];
const tripClasses = ['Review', 'Business', 'Personal'];
const monthNames = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

class MileagePrefs {
  final String mode;
  final String platform;
  final String vehicle;
  final String driver;
  final int startMonth;

  const MileagePrefs({
    this.mode = 'manual',
    this.platform = 'Other',
    this.vehicle = '',
    this.driver = '',
    this.startMonth = 1,
  });

  factory MileagePrefs.fromJson(Object? value) {
    final data = asMap(value);
    return MileagePrefs(
      mode: mileageModes.containsKey(data['mode']) ? data['mode'] : 'manual',
      platform: deliveryApps.contains(data['platform']) ? data['platform'] : 'Other',
      vehicle: data['vehicle']?.toString() ?? '',
      driver: data['driver']?.toString() ?? '',
      startMonth: asInt(data['startMonth'], 1, 1, 12),
    );
  }

  Map<String, dynamic> toJson() => {
    'mode': mode,
    'platform': platform,
    'driver': driver,
    'vehicle': vehicle,
    'startMonth': startMonth,
  };

  int yearFor(DateTime date) => date.year - (date.month < startMonth ? 1 : 0);
  String bound(int year) => '$year-${startMonth.toString().padLeft(2, '0')}-01';
}

const metersPerMile = 1609.344;
String milesText(num meters) => '${(meters / metersPerMile).toStringAsFixed(2)} mi';

class MileageState {
  Map<String, dynamic> live = {};
  List<Map<String, dynamic>> trips = [];
  Timer? timer;
  bool disposed = false;
  bool polling = false;
  int? year;

  bool get active => live['active'] == true;
  bool get running => active || live['starting'] == true;
  bool get paused => live['paused'] == true;
  String get distance => milesText(asDouble(live['meters']) ?? 0);
  String get signal {
    if (paused) return 'Paused';
    if (live['signal'] != true) return 'Waiting for GPS';
    final speed = asDouble(live['mph']);
    return speed == null ? 'GPS active' : '${speed.round()} mph';
  }

  String get driveLabel => active ? '$signal · $distance' : 'GPS mileage';
}

class MileageTotals {
  final Map<String, double> days = {};
  final Map<String, double> running = {};
  final Map<String, List<Map<String, dynamic>>> details = {};
  final Set<int> years = {};
  final int year;
  double lifetime = 0;
  double today = 0;
  double total = 0;
  double business = 0;
  double review = 0;

  MileageTotals(MileageState state, MileagePrefs prefs, DateTime now)
      : year = state.year ?? prefs.yearFor(now) {
    years.addAll([year, prefs.yearFor(now)]);
    final todayKey = now.toIso8601String().substring(0, 10);
    final rows = [
      ...state.trips.where((row) => row['id'] != state.live['id']),
      if (state.active) state.live,
    ];
    for (final row in rows) {
      final daily = asMap(row['daily'] ?? const {});
      for (final entry in daily.entries) {
        final date = DateTime.tryParse(entry.key);
        final meters = asDouble(entry.value);
        if (date == null || meters == null || meters < 0) continue;
        final period = prefs.yearFor(date);
        years.add(period);
        lifetime += meters;
        if (entry.key == todayKey) today += meters;
        if (period != year) continue;
        final day = entry.key;
        days[day] = (days[day] ?? 0) + meters;
        (details[day] ??= []).add(row);
        if (row['category'] == 'Business') business += meters;
        if (row['category'] != 'Business' && row['category'] != 'Personal') {
          review += meters;
        }
      }
    }
    for (final day in days.keys.toList()..sort()) {
      total += days[day]!;
      running[day] = total;
    }
  }
}

extension MileageOperations on DriveController {
  Future<void> pollMileage() async {
    if (mileage.polling || mileage.disposed) return;
    mileage.polling = true;
    try {
      final next = await native.call('mileageStatus');
      if (mileage.disposed || (busy && initialized && mileage.live.isNotEmpty)) {
        return;
      }
      final ended = mileage.running && next['active'] != true && next['starting'] != true;
      mileage.live = next;
      if (ended && page == Page.mileage) {
        mileage.trips = await native.list('trips');
      }
      if (!mileage.disposed) refresh();
    } catch (e) {
      if (!mileage.disposed) {
        error = 'Mileage status unavailable. $e';
        refresh();
      }
    } finally {
      mileage.polling = false;
    }
  }

  Future<void> startTrip() => operation(() async {
    if (mileage.running) return;
    await permissions.notification();
    await permissions.location();
    mileage.live = await native.call('mileageStart', settings.mileage.toJson());
  });

  Future<void> loadTrips() => operation(() async {
    mileage.live = await native.call('mileageStatus');
    mileage.trips = await native.list('trips');
  });

  Future<void> tripAction(String action, [Map<String, dynamic>? fields]) => operation(() async {
    if (action == 'resume') await permissions.location();
    mileage.live = await native.call('mileageAction', {'action': action, ...?fields});
    if (action != 'pause' && action != 'resume') {
      mileage.trips = await native.list('trips');
    }
  });

  Future<void> exportMileage(String format, int year, {bool share = false, bool all = false}) =>
      operation(() async {
        final prefs = settings.mileage;
        final result = await native.call('mediaAction', {
          'action': share ? 'shareReport' : 'saveReport',
          'format': format,
          'driver': prefs.driver,
          'from': prefs.bound(year),
          'until': prefs.bound(year + 1),
          'all': all,
        });
        if (!share && result['ok'] == true) notice = 'Mileage report saved.';
      });

  Future<void> saveGps(Recording clip) => operation(() async {
    if (recorder.active) throw StateError('Stop recording first.');
    final result = await native.call('mediaAction', {
      'action': 'saveReport',
      'format': 'gps',
      'session': clip.sessionId,
      'from': clip.started.millisecondsSinceEpoch,
      'to': clip.ended.millisecondsSinceEpoch,
    });
    if (result['ok'] == true) notice = 'Clip GPS readings saved.';
  });
}

class MileagePage extends StatelessWidget {
  final DriveController controller;
  const MileagePage({super.key, required this.controller});

  Future<void> edit(BuildContext context, [Map<String, dynamic>? trip]) async {
    final config = trip == null;
    final values = Map<String, dynamic>.from(trip ?? controller.settings.mileage.toJson());
    final form = GlobalKey<FormState>();
    Widget field(String key, String label, {bool numeric = false}) => Padding(
      padding: const EdgeInsets.only(top: 12),
      child: TextFormField(
        initialValue: values[key]?.toString() ?? '',
        maxLength: numeric ? 12 : 55,
        keyboardType: numeric ? const TextInputType.numberWithOptions(decimal: true) : TextInputType.text,
        decoration: InputDecoration(labelText: label, counterText: ''),
        onChanged: (s) => values[key] = s.trim(),
        validator: (s) {
          if (numeric) {
            final a = (values['odoStart'] ?? '').toString();
            final b = (values['odoEnd'] ?? '').toString();
            if (a.isEmpty && b.isEmpty) return null;
            final x = double.tryParse(a);
            final y = double.tryParse(b);
            if (x == null || y == null || !x.isFinite || !y.isFinite || x < 0 || y < x) {
              return 'Enter a valid start and end';
            }
          }
          return null;
        },
      ),
    );
    Widget select(String key, String label, List<String> options) => Padding(
      padding: const EdgeInsets.only(top: 12),
      child: DropdownButtonFormField<String>(
        isExpanded: true,
        initialValue: options.contains(values[key]) ? values[key] : options.last,
        decoration: InputDecoration(labelText: label),
        items: [for (final option in options) DropdownMenuItem(value: option, child: Text(option))],
        onChanged: (v) => values[key] = v,
      ),
    );
    final action = await showDialog<String>(
      context: context,
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text(config ? 'Mileage settings' : 'Review trip'),
        content: SizedBox(
          width: 420,
          child: Form(
            key: form,
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (config) field('driver', 'Driver name for reports'),
                select('platform', 'Delivery platform', deliveryApps),
                field('vehicle', 'Vehicle'),
                if (config) ...[
                  const SizedBox(height: 12),
                  DropdownButtonFormField<int>(
                    initialValue: values['startMonth'],
                    decoration: const InputDecoration(labelText: 'Tax year begins'),
                    items: [
                      for (int i = 0; i < 12; i++)
                        DropdownMenuItem(value: i + 1, child: Text('${monthNames[i]} 1')),
                    ],
                    onChanged: (v) => values['startMonth'] = v,
                  ),
                ] else ...[
                  select('category', 'Trip type', tripClasses),
                  field('destination', 'Destination or delivery area'),
                  field('purpose', 'Business purpose'),
                  field('odoStart', 'Start odometer (optional)', numeric: true),
                  field('odoEnd', 'End odometer (optional)', numeric: true),
                ],
              ],
            ),
          ),
        ),
        actions: [
          if (!config)
            TextButton(
              onPressed: () => Navigator.pop(ctx, 'delete'),
              child: const Text('Delete', style: TextStyle(color: ColorsX.red)),
            ),
          TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Cancel')),
          FilledButton(onPressed: () {
            if (form.currentState!.validate()) Navigator.pop(ctx, 'save');
          }, child: const Text('Save')),
        ],
      ),
    );
    if (action == 'delete' && context.mounted) {
      final confirmed = await showDialog<bool>(
        context: context,
        builder: (ctx) => AlertDialog(
          title: const Text('Delete this trip?'),
          content: const Text('This also deletes its paired GPS readings. Saved videos are unaffected.'),
          actions: [
            TextButton(onPressed: () => Navigator.pop(ctx), child: const Text('Cancel')),
            FilledButton(onPressed: () => Navigator.pop(ctx, true), child: const Text('Delete')),
          ],
        ),
      );
      if (confirmed == true) {
        await controller.tripAction('delete', {'id': values['id']});
      }
    } else if (action == 'save') {
      if (config) {
        controller.mileage.year = null;
        await controller.updateSettings({'mileage': values});
      } else {
        await controller.tripAction('edit', values);
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final c = controller;
    final m = c.mileage;
    final prefs = c.settings.mileage;
    final totals = MileageTotals(m, prefs, DateTime.now());
    final year = totals.year;
    final dates = totals.running.keys.toList().reversed.toList();
    final locked = c.busy || c.recorder.active || m.running;
    final canExport = !c.busy && dates.any((d) => totals.details[d]!.any((r) => r['active'] != true));
    Widget stat(String title, double value, Color color) => SizedBox(
      width: 142,
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Text(title, style: const TextStyle(color: ColorsX.muted, fontSize: 12)),
        Text(milesText(value), style: TextStyle(color: color, fontWeight: FontWeight.bold, fontSize: 18)),
      ]),
    );
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Row(children: [
          const Expanded(child: Text('Mileage', style: TextStyle(fontSize: 28, fontWeight: FontWeight.w800))),
          IconButton(
            tooltip: 'Driver, platform, vehicle and tax year',
            onPressed: locked ? null : () => edit(context),
            icon: const Icon(Icons.tune_rounded),
          ),
        ]),
        const SizedBox(height: 10),
        Panel(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(m.active ? '${m.live['platform']}  ·  ${m.signal}' : m.running ? 'Starting GPS…' : 'GPS off',
              style: TextStyle(color: m.active && !m.paused ? ColorsX.green : ColorsX.muted)),
          const SizedBox(height: 6),
          Wrap(spacing: 10, runSpacing: 8, crossAxisAlignment: WrapCrossAlignment.center, children: [
            if (m.active) Text(m.distance, style: const TextStyle(fontSize: 28, fontWeight: FontWeight.w800)),
            if (m.active) ...[
              FilledButton.tonalIcon(
                onPressed: c.busy ? null : () => c.tripAction(m.paused ? 'resume' : 'pause'),
                icon: Icon(m.paused ? Icons.play_arrow : Icons.pause),
                label: Text(m.paused ? 'Resume' : 'Pause'),
              ),
              FilledButton.icon(
                onPressed: c.busy ? null : () => c.tripAction('stop'),
                icon: const Icon(Icons.stop), label: const Text('Finish trip'),
              ),
            ] else ...[
              FilledButton.icon(
                onPressed: c.busy || m.running ? null : c.startTrip,
                icon: const Icon(Icons.route_rounded), label: const Text('Start trip'),
              ),
              TextButton.icon(
                onPressed: locked ? null : () => edit(context),
                icon: const Icon(Icons.edit_outlined),
                label: Text('${prefs.platform} · Trip settings'),
              ),
            ],
          ]),
          if (m.live['error'] != null)
            Text(m.live['error'].toString(), style: const TextStyle(color: ColorsX.amber)),
          if (asInt(m.live['gaps'], 0) > 0)
            const Text('GPS signal gap. Check the distance after your trip.', style: TextStyle(color: ColorsX.amber)),
          const SizedBox(height: 12),
          DropdownButtonFormField<String>(
            key: ValueKey(prefs.mode),
            initialValue: prefs.mode,
            isExpanded: true,
            decoration: const InputDecoration(labelText: 'Automatic tracking'),
            items: [for (final e in mileageModes.entries) DropdownMenuItem(value: e.key, child: Text(e.value))],
            onChanged: locked ? null : (value) {
              if (value != null) {
                c.updateSettings({'mileage': {...prefs.toJson(), 'mode': value}});
              }
            },
          ),
          const SizedBox(height: 8),
          Text(prefs.mode == 'camera'
              ? 'Recording starts a trip and saves time, speed and coordinates for the camera. A manual trip continues when recording stops.'
              : 'Precise GPS measures miles while you use other apps. Pause stops location updates. Trips stay encrypted on this phone.',
              style: const TextStyle(color: ColorsX.muted, fontSize: 12)),
        ])),
        const SizedBox(height: 12),
        Panel(child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          DropdownButton<int>(
            value: year,
            items: [
              for (final y in totals.years.toList()..sort((a, b) => b.compareTo(a)))
                DropdownMenuItem(value: y, child: Text('Tax year from ${monthNames[prefs.startMonth - 1]} 1, $y')),
            ],
            onChanged: (y) { m.year = y; c.refresh(); },
          ),
          const SizedBox(height: 8),
          Wrap(spacing: 12, runSpacing: 14, children: [
            stat('Today', totals.today, ColorsX.text),
            stat('Selected year', totals.total, ColorsX.cyan),
            stat('All time', totals.lifetime, ColorsX.text),
            stat('Business · year', totals.business, ColorsX.green),
            stat('Review · year', totals.review, ColorsX.amber),
          ]),
          const SizedBox(height: 14),
          Wrap(spacing: 8, runSpacing: 6, children: [
            FilledButton.tonalIcon(
              onPressed: canExport ? () => c.exportMileage('pdf', year) : null,
              icon: const Icon(Icons.picture_as_pdf_outlined), label: const Text('Save PDF'),
            ),
            OutlinedButton(onPressed: canExport ? () => c.exportMileage('csv', year) : null, child: const Text('Save CSV')),
            OutlinedButton.icon(
              onPressed: canExport ? () => c.exportMileage('csv', year, share: true) : null,
              icon: const Icon(Icons.share_outlined), label: const Text('Share CSV'),
            ),
            TextButton(
              onPressed: c.busy || m.trips.isEmpty ? null : () => c.exportMileage('csv', year, share: true, all: true),
              child: const Text('Share all years CSV'),
            ),
          ]),
          const SizedBox(height: 8),
          const Text('Exports contain finished trips only. PDF and CSV files are unencrypted. Choose a trusted app for backup.',
              style: TextStyle(color: ColorsX.muted, fontSize: 12)),
        ])),
        const SizedBox(height: 20),
        const Text('Daily log', style: TextStyle(fontSize: 20, fontWeight: FontWeight.bold)),
        const SizedBox(height: 6),
        if (dates.isEmpty) const Text('Your first trip will appear here.'),
        for (final day in dates)
          ExpansionTile(
            key: PageStorageKey(day),
            title: Text('$day    ·    ${milesText(totals.days[day]!)}'),
            subtitle: Text('Running total  ${milesText(totals.running[day]!)}'),
            children: [
              for (final row in totals.details[day]!)
                ListTile(
                  title: Text('${row['platform']} · ${milesText(asDouble(asMap(row['daily'])[day]) ?? 0)}'),
                  subtitle: Text(row['active'] == true ? m.signal
                      : '${row['start'].toString().substring(11, 16)} · ${row['category']}'
                        '${row['closed'] == true ? '' : ' · Interrupted'}'
                        '${asInt(row['gaps'], 0) > 0 ? ' · GPS gap' : ''}'
                        '${asInt(row['fixes'], 0) < 2 ? ' · Check distance' : ''}'),
                  trailing: row['active'] == true ? null : const Icon(Icons.edit_outlined),
                  onTap: row['active'] == true || c.busy ? null : () => edit(context, row),
                ),
            ],
          ),
      ],
    );
  }
}
