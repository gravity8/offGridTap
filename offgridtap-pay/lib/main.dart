import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

// UI only. Every action goes to native Kotlin (Engine) over this channel; native pushes events
// back as invokeMethod("event", map). No crypto, NFC or protocol logic lives in Dart.
const _channel = MethodChannel('offgridtap/pay');

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  final app = AppState();
  runApp(PayApp(app: app));
  app.init();
}

// ---------------------------------------------------------------------------------------------
// State

class AppState extends ChangeNotifier {
  Map<String, dynamic> state = {};
  final List<String> log = [];
  final _events = StreamController<Map<String, dynamic>>.broadcast();
  Stream<Map<String, dynamic>> get events => _events.stream;
  bool terminal = false;
  String? progress;
  bool loaded = false;

  bool get setUp => state['setUp'] == true;
  int? get available => (state['available'] as num?)?.toInt();
  int get offlineRoom => (state['offlineRoom'] as num?)?.toInt() ?? 0;
  int get offlineLimit => (state['offlineLimit'] as num?)?.toInt() ?? 0;
  String get name => (state['name'] as String?) ?? '';
  List<Map<String, dynamic>> get history => ((state['history'] as List?) ?? [])
      .map((e) => Map<String, dynamic>.from(e as Map))
      .toList();

  Future<void> init() async {
    _channel.setMethodCallHandler((call) async {
      if (call.method != 'event') return null;
      final e = _deep(call.arguments as Map);
      if (e['state'] is Map) state = Map<String, dynamic>.from(e['state'] as Map);
      switch (e['type']) {
        case 'log':
          log.add(e['text'] as String);
          if (log.length > 400) log.removeAt(0);
          break;
        case 'progress':
          progress = e['text'] as String;
          break;
        case 'setupDone':
        case 'setupFailed':
        case 'syncDone':
        case 'syncFailed':
          progress = null;
          break;
      }
      _events.add(e);
      notifyListeners();
      return null;
    });
    await reload();
    loaded = true;
    notifyListeners();
    if (setUp) _channel.invokeMethod('refresh');
  }

  Future<void> reload() async {
    final s = await _channel.invokeMethod('state');
    state = _deep(s as Map);
    notifyListeners();
  }

  Future<dynamic> send(String method, [Map<String, dynamic>? args]) => _channel.invokeMethod(method, args);

  void toggleTerminal() {
    terminal = !terminal;
    notifyListeners();
  }

  static Map<String, dynamic> _deep(Map m) => m.map((k, v) => MapEntry(k.toString(), v));
}

String naira(int kobo) {
  final whole = (kobo ~/ 100).toString();
  final buf = StringBuffer();
  for (var i = 0; i < whole.length; i++) {
    if (i > 0 && (whole.length - i) % 3 == 0) buf.write(',');
    buf.write(whole[i]);
  }
  final k = kobo % 100;
  return k == 0 ? '₦$buf' : '₦$buf.${k.toString().padLeft(2, '0')}';
}

const _green = Color(0xFF0B6B53);
const _ink = Color(0xFF10211C);

// ---------------------------------------------------------------------------------------------
// App

class PayApp extends StatelessWidget {
  const PayApp({super.key, required this.app});
  final AppState app;

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'OffGridTap Pay',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(useMaterial3: true, colorSchemeSeed: _green, brightness: Brightness.light),
      darkTheme: ThemeData(useMaterial3: true, colorSchemeSeed: _green, brightness: Brightness.dark),
      home: AnimatedBuilder(
        animation: app,
        builder: (context, _) {
          if (!app.loaded) return const Scaffold(body: Center(child: CircularProgressIndicator()));
          return app.setUp ? HomeScreen(app: app) : SetupScreen(app: app);
        },
      ),
    );
  }
}

// ---------------------------------------------------------------------------------------------
// Setup (once per phone, online)

class SetupScreen extends StatefulWidget {
  const SetupScreen({super.key, required this.app});
  final AppState app;
  @override
  State<SetupScreen> createState() => _SetupScreenState();
}

class _SetupScreenState extends State<SetupScreen> {
  final _platform = TextEditingController(text: 'http://');
  final _bank = TextEditingController(text: 'http://');
  final _admin = TextEditingController();
  final _partner = TextEditingController();
  final _name = TextEditingController();
  final _opening = TextEditingController(text: '50000');
  final _offline = TextEditingController(text: '20000');
  String? _error;
  StreamSubscription? _sub;

  @override
  void initState() {
    super.initState();
    _sub = widget.app.events.listen((e) {
      if (e['type'] == 'setupFailed') setState(() => _error = e['reason'] as String?);
    });
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  void _go() {
    setState(() => _error = null);
    widget.app.send('setup', {
      'platformUrl': _platform.text.trim(),
      'bankUrl': _bank.text.trim(),
      'adminToken': _admin.text.trim(),
      'partnerToken': _partner.text.trim(),
      'name': _name.text.trim().isEmpty ? 'My shop' : _name.text.trim(),
      'openingBalance': (int.tryParse(_opening.text) ?? 50000) * 100,
      'offlineAmount': (int.tryParse(_offline.text) ?? 20000) * 100,
    });
  }

  @override
  Widget build(BuildContext context) {
    final busy = widget.app.progress != null;
    return Scaffold(
      appBar: AppBar(title: const Text('Set up this phone')),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          const Text('Connect to the OffGridTap sandbox once. After that, payments work offline.'),
          const SizedBox(height: 16),
          _field(_platform, 'Platform address', 'https://… or http://IP:8080'),
          _field(_bank, 'Bank address', 'https://… or http://IP:8081'),
          _field(_admin, 'Admin token', 'from your .env', secret: true),
          _field(_partner, 'Bank token', 'from your .env', secret: true),
          _field(_name, 'Your name (shown to payers)', 'e.g. David\'s Stall'),
          Row(children: [
            Expanded(child: _field(_opening, 'Opening balance ₦', '', number: true)),
            const SizedBox(width: 12),
            Expanded(child: _field(_offline, 'Offline money ₦', '', number: true)),
          ]),
          const SizedBox(height: 8),
          FilledButton(onPressed: busy ? null : _go, child: const Text('Set up this phone')),
          const SizedBox(height: 16),
          if (busy) Row(children: [
            const SizedBox(width: 18, height: 18, child: CircularProgressIndicator(strokeWidth: 2)),
            const SizedBox(width: 12),
            Expanded(child: Text(widget.app.progress!)),
          ]),
          if (_error != null)
            Text('Setup failed: $_error', style: TextStyle(color: Theme.of(context).colorScheme.error)),
        ],
      ),
    );
  }

  Widget _field(TextEditingController c, String label, String hint, {bool secret = false, bool number = false}) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: TextField(
        controller: c,
        obscureText: secret,
        keyboardType: number ? TextInputType.number : TextInputType.url,
        autocorrect: false,
        decoration: InputDecoration(labelText: label, hintText: hint, border: const OutlineInputBorder()),
      ),
    );
  }
}

// ---------------------------------------------------------------------------------------------
// Home: balance, history, Send / Receive

class HomeScreen extends StatefulWidget {
  const HomeScreen({super.key, required this.app});
  final AppState app;
  @override
  State<HomeScreen> createState() => _HomeScreenState();
}

class _HomeScreenState extends State<HomeScreen> {
  StreamSubscription? _sub;

  @override
  void initState() {
    super.initState();
    _sub = widget.app.events.listen((e) {
      if (!mounted) return;
      final m = ScaffoldMessenger.of(context);
      switch (e['type']) {
        case 'syncDone':
          m.showSnackBar(const SnackBar(content: Text('Synced with your bank')));
          break;
        case 'syncFailed':
          m.showSnackBar(SnackBar(content: Text('Sync failed: ${e['reason']}')));
          break;
      }
    });
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final app = widget.app;
    return Scaffold(
      appBar: AppBar(
        title: Text(app.name.isEmpty ? 'OffGridTap' : app.name),
        actions: [
          IconButton(
            tooltip: 'Sync with the bank',
            icon: app.progress != null
                ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
                : const Icon(Icons.sync),
            onPressed: app.progress != null ? null : () => app.send('sync'),
          ),
          IconButton(
            tooltip: app.terminal ? 'Hide terminal' : 'Show terminal',
            icon: Icon(app.terminal ? Icons.terminal : Icons.terminal_outlined),
            onPressed: app.toggleTerminal,
          ),
          PopupMenuButton<String>(
            onSelected: (v) {
              if (v == 'reset') _confirmReset(context);
            },
            itemBuilder: (_) => const [PopupMenuItem(value: 'reset', child: Text('Reset this phone'))],
          ),
        ],
      ),
      body: Column(
        children: [
          Expanded(
            child: RefreshIndicator(
              onRefresh: () async => app.send('refresh'),
              child: ListView(
                padding: const EdgeInsets.fromLTRB(16, 8, 16, 16),
                children: [
                  _BalanceCard(app: app),
                  if (app.progress != null)
                    Padding(
                      padding: const EdgeInsets.only(top: 12),
                      child: Text(app.progress!, style: Theme.of(context).textTheme.bodySmall),
                    ),
                  const SizedBox(height: 20),
                  Text('Transactions', style: Theme.of(context).textTheme.titleMedium),
                  const SizedBox(height: 4),
                  if (app.history.isEmpty)
                    const Padding(
                      padding: EdgeInsets.symmetric(vertical: 24),
                      child: Text('No payments yet. Tap Send or Receive to make one.'),
                    ),
                  ...app.history.map((h) => _HistoryTile(h: h)),
                ],
              ),
            ),
          ),
          AnimatedSize(
            duration: const Duration(milliseconds: 200),
            child: app.terminal ? _Terminal(lines: app.log) : const SizedBox(width: double.infinity),
          ),
        ],
      ),
      bottomNavigationBar: SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 12),
          child: Row(children: [
            Expanded(
              child: FilledButton.icon(
                style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(56)),
                onPressed: () => _openSend(context),
                icon: const Icon(Icons.arrow_upward),
                label: const Text('Send'),
              ),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: FilledButton.tonalIcon(
                style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(56)),
                onPressed: () => _openReceive(context),
                icon: const Icon(Icons.arrow_downward),
                label: const Text('Receive'),
              ),
            ),
          ]),
        ),
      ),
    );
  }

  void _openSend(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      isDismissible: false,
      builder: (_) => SendSheet(app: widget.app),
    );
  }

  void _openReceive(BuildContext context) {
    showModalBottomSheet(
      context: context,
      isScrollControlled: true,
      isDismissible: false,
      builder: (_) => ReceiveSheet(app: widget.app),
    );
  }

  void _confirmReset(BuildContext context) {
    showDialog(
      context: context,
      builder: (c) => AlertDialog(
        title: const Text('Reset this phone?'),
        content: const Text('Deletes this phone\'s keys, offline money and history. Unsynced payments are lost.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c), child: const Text('Cancel')),
          FilledButton(
            onPressed: () {
              Navigator.pop(c);
              widget.app.send('reset');
            },
            child: const Text('Reset'),
          ),
        ],
      ),
    );
  }
}

class _BalanceCard extends StatelessWidget {
  const _BalanceCard({required this.app});
  final AppState app;

  @override
  Widget build(BuildContext context) {
    // One balance: what the bank holds for offline use is still the customer's money. Available
    // (balance − hold) plus the offline money not yet spent is right before sync (the phone knows
    // what it spent) and after it (the capture shrinks the hold by the same amount).
    final avail = app.available;
    final total = avail == null ? null : avail + app.offlineRoom;
    final limit = app.offlineLimit;
    final at = (app.state['balanceAt'] as num?)?.toInt() ?? 0;
    final updated = at == 0 ? 'not yet' : _ago(DateTime.fromMillisecondsSinceEpoch(at));
    return Container(
      padding: const EdgeInsets.all(20),
      decoration: BoxDecoration(
        gradient: const LinearGradient(colors: [_green, Color(0xFF0E4D3E)]),
        borderRadius: BorderRadius.circular(20),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Text('Balance', style: TextStyle(color: Colors.white70)),
          const SizedBox(height: 6),
          Text(total == null ? '—' : naira(total),
              style: const TextStyle(color: Colors.white, fontSize: 34, fontWeight: FontWeight.w600)),
          if (limit > 0) ...[
            const SizedBox(height: 16),
            Row(children: [
              const Icon(Icons.wifi_off, color: Colors.white70, size: 16),
              const SizedBox(width: 6),
              Expanded(
                child: Text('Offline limit left: ${naira(app.offlineRoom)} of ${naira(limit)}',
                    style: const TextStyle(color: Colors.white70, fontSize: 13)),
              ),
            ]),
            const SizedBox(height: 8),
            ClipRRect(
              borderRadius: BorderRadius.circular(4),
              child: LinearProgressIndicator(
                value: app.offlineRoom / limit,
                minHeight: 6,
                color: Colors.white,
                backgroundColor: Colors.white.withValues(alpha: 0.2),
              ),
            ),
          ],
          const SizedBox(height: 10),
          Text('Updated $updated · pull down to refresh', style: const TextStyle(color: Colors.white60, fontSize: 12)),
        ],
      ),
    );
  }
}

class _HistoryTile extends StatelessWidget {
  const _HistoryTile({required this.h});
  final Map<String, dynamic> h;

  @override
  Widget build(BuildContext context) {
    final sent = h['dir'] == 'sent';
    final status = h['status'] as String;
    final failed = status.startsWith('failed');
    final cs = Theme.of(context).colorScheme;
    final who = (h['who'] as String).isEmpty ? (sent ? 'Payment' : 'Offline payment') : h['who'] as String;
    final amount = (h['amount'] as num).toInt();
    return ListTile(
      contentPadding: EdgeInsets.zero,
      leading: CircleAvatar(
        backgroundColor: failed ? cs.errorContainer : (sent ? cs.secondaryContainer : cs.primaryContainer),
        child: Icon(failed ? Icons.close : (sent ? Icons.arrow_upward : Icons.arrow_downward),
            color: failed ? cs.onErrorContainer : null),
      ),
      title: Text(sent ? 'To $who' : 'Received'),
      subtitle: Text('${_ago(DateTime.fromMillisecondsSinceEpoch((h['at'] as num).toInt()))} · ${_statusText(status)}'),
      trailing: Text(
        '${sent ? '−' : '+'}${naira(amount)}',
        style: TextStyle(
          fontWeight: FontWeight.w600,
          decoration: failed ? TextDecoration.lineThrough : null,
          color: failed ? cs.outline : (sent ? null : Colors.green.shade700),
        ),
      ),
    );
  }

  String _statusText(String s) {
    if (s == 'offline') return 'Offline · not synced yet';
    if (s == 'synced') return 'Synced';
    return s[0].toUpperCase() + s.substring(1);
  }
}

class _Terminal extends StatelessWidget {
  const _Terminal({required this.lines});
  final List<String> lines;

  @override
  Widget build(BuildContext context) {
    return Container(
      height: 200,
      width: double.infinity,
      color: _ink,
      padding: const EdgeInsets.all(8),
      child: ListView.builder(
        reverse: true,
        itemCount: lines.length,
        itemBuilder: (_, i) => Text(lines[lines.length - 1 - i],
            style: const TextStyle(color: Color(0xFF9FE6C8), fontFamily: 'monospace', fontSize: 11)),
      ),
    );
  }
}

String _ago(DateTime t) {
  final d = DateTime.now().difference(t);
  if (d.inSeconds < 60) return 'just now';
  if (d.inMinutes < 60) return '${d.inMinutes} min ago';
  if (d.inHours < 24) return '${d.inHours} h ago';
  return '${t.day}/${t.month}/${t.year}';
}

// ---------------------------------------------------------------------------------------------
// Payment status sheet (shared look)

class _Status extends StatelessWidget {
  const _Status({required this.icon, required this.title, this.body, this.color, this.busy = false});
  final IconData icon;
  final String title;
  final String? body;
  final Color? color;
  final bool busy;

  @override
  Widget build(BuildContext context) {
    return Column(mainAxisSize: MainAxisSize.min, children: [
      if (busy)
        const SizedBox(width: 64, height: 64, child: CircularProgressIndicator())
      else
        Icon(icon, size: 64, color: color ?? Theme.of(context).colorScheme.primary),
      const SizedBox(height: 16),
      Text(title, textAlign: TextAlign.center, style: Theme.of(context).textTheme.titleLarge),
      if (body != null) ...[
        const SizedBox(height: 8),
        Text(body!, textAlign: TextAlign.center),
      ],
    ]);
  }
}

// ---------------------------------------------------------------------------------------------
// Receive: amount → tap 1 → payer confirms → tap 2 → paid

class ReceiveSheet extends StatefulWidget {
  const ReceiveSheet({super.key, required this.app});
  final AppState app;
  @override
  State<ReceiveSheet> createState() => _ReceiveSheetState();
}

enum _Rx { amount, tap1, tap2, done, failed }

class _ReceiveSheetState extends State<ReceiveSheet> {
  final _amount = TextEditingController();
  _Rx _step = _Rx.amount;
  String? _hint;
  String? _reason;
  int _kobo = 0;
  StreamSubscription? _sub;

  @override
  void initState() {
    super.initState();
    _sub = widget.app.events.listen((e) {
      switch (e['type']) {
        case 'receiveWaiting':
          HapticFeedback.mediumImpact();
          setState(() {
            _step = e['step'] == 1 ? _Rx.tap1 : _Rx.tap2;
            _hint = null;
          });
          break;
        case 'received':
          HapticFeedback.heavyImpact();
          setState(() => _step = _Rx.done);
          break;
        case 'receiveFailed':
          HapticFeedback.vibrate();
          setState(() {
            _step = _Rx.failed;
            _reason = e['reason'] as String?;
          });
          break;
        case 'hint':
          setState(() => _hint = e['text'] as String?);
          break;
      }
    });
  }

  @override
  void dispose() {
    _sub?.cancel();
    super.dispose();
  }

  Future<void> _request() async {
    final naira = int.tryParse(_amount.text.replaceAll(',', '')) ?? 0;
    if (naira <= 0) return;
    _kobo = naira * 100;
    final problem = await widget.app.send('startReceive', {'amount': _kobo});
    if (problem != null) {
      setState(() {
        _step = _Rx.failed;
        _reason = problem as String;
      });
    }
  }

  void _close() {
    if (_step == _Rx.tap1 || _step == _Rx.tap2) widget.app.send('cancelReceive');
    Navigator.pop(context);
  }

  @override
  Widget build(BuildContext context) {
    Widget body;
    switch (_step) {
      case _Rx.amount:
        body = Column(mainAxisSize: MainAxisSize.min, children: [
          Text('Receive money', style: Theme.of(context).textTheme.titleLarge),
          const SizedBox(height: 16),
          TextField(
            controller: _amount,
            autofocus: true,
            keyboardType: TextInputType.number,
            style: const TextStyle(fontSize: 32, fontWeight: FontWeight.w600),
            textAlign: TextAlign.center,
            decoration: const InputDecoration(prefixText: '₦ ', hintText: '0', border: InputBorder.none),
          ),
          const SizedBox(height: 16),
          FilledButton(
            style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(52)),
            onPressed: _request,
            child: const Text('Request payment'),
          ),
        ]);
        break;
      case _Rx.tap1:
        body = _Status(icon: Icons.contactless, busy: true, title: 'Ask them to tap',
            body: 'Hold the payer\'s phone to the back of yours. They must be on their Send screen.\n${_hint ?? ''}');
        break;
      case _Rx.tap2:
        body = _Status(icon: Icons.fingerprint, busy: true, title: 'Payer is confirming ${naira(_kobo)}',
            body: 'When they\'ve used their fingerprint, tap the phones together again.\n${_hint ?? ''}');
        break;
      case _Rx.done:
        body = _Status(icon: Icons.check_circle, color: Colors.green.shade600, title: 'Received ${naira(_kobo)}',
            body: 'Paid offline. Your bank is credited when either phone syncs.\n${_hint ?? ''}');
        break;
      case _Rx.failed:
        body = _Status(icon: Icons.error, color: Theme.of(context).colorScheme.error, title: 'Payment failed',
            body: _reason);
        break;
    }
    return Padding(
      padding: EdgeInsets.fromLTRB(24, 24, 24, 24 + MediaQuery.of(context).viewInsets.bottom),
      child: Column(mainAxisSize: MainAxisSize.min, children: [
        body,
        const SizedBox(height: 20),
        TextButton(
          onPressed: _close,
          child: Text(_step == _Rx.done || _step == _Rx.failed ? 'Done' : 'Cancel'),
        ),
      ]),
    );
  }
}

// ---------------------------------------------------------------------------------------------
// Send: ready → tap 1 shows the request → fingerprint → tap 2 → sent

class SendSheet extends StatefulWidget {
  const SendSheet({super.key, required this.app});
  final AppState app;
  @override
  State<SendSheet> createState() => _SendSheetState();
}

enum _Tx { ready, confirm, tap2, done, failed }

class _SendSheetState extends State<SendSheet> {
  _Tx _step = _Tx.ready;
  int _kobo = 0;
  String _merchant = '';
  String? _reason;
  StreamSubscription? _sub;

  @override
  void initState() {
    super.initState();
    _sub = widget.app.events.listen((e) {
      switch (e['type']) {
        case 'tap':
          HapticFeedback.selectionClick();
          break;
        case 'request':
          HapticFeedback.mediumImpact();
          setState(() {
            _step = _Tx.confirm;
            _kobo = (e['amount'] as num).toInt();
            _merchant = e['merchant'] as String;
          });
          break;
        case 'approved':
          setState(() => _step = _Tx.tap2);
          break;
        case 'sent':
          HapticFeedback.heavyImpact();
          setState(() => _step = _Tx.done);
          break;
        case 'sendFailed':
          HapticFeedback.vibrate();
          setState(() {
            _step = _Tx.failed;
            _reason = e['reason'] as String?;
          });
          break;
        case 'authCancelled':
          setState(() => _step = _Tx.confirm);
          break;
      }
    });
    _start();
  }

  Future<void> _start() async {
    final problem = await widget.app.send('startSend');
    if (problem != null && mounted) {
      setState(() {
        _step = _Tx.failed;
        _reason = problem as String;
      });
    }
  }

  @override
  void dispose() {
    _sub?.cancel();
    widget.app.send('stopSend');
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    Widget body;
    switch (_step) {
      case _Tx.ready:
        body = _Status(icon: Icons.contactless, busy: true, title: 'Hold near the receiver',
            body: 'Put the back of your phone on the receiver\'s phone. Offline money ready: ${naira(widget.app.offlineRoom)}');
        break;
      case _Tx.confirm:
        body = Column(mainAxisSize: MainAxisSize.min, children: [
          Text('Pay', style: Theme.of(context).textTheme.titleMedium),
          const SizedBox(height: 4),
          Text(naira(_kobo), style: const TextStyle(fontSize: 40, fontWeight: FontWeight.w700)),
          const SizedBox(height: 4),
          Row(mainAxisAlignment: MainAxisAlignment.center, children: [
            const Icon(Icons.verified, size: 18, color: _green),
            const SizedBox(width: 4),
            Text('to $_merchant'),
          ]),
          const SizedBox(height: 20),
          FilledButton.icon(
            style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(52)),
            onPressed: () => widget.app.send('approve'),
            icon: const Icon(Icons.fingerprint),
            label: const Text('Confirm with fingerprint'),
          ),
        ]);
        break;
      case _Tx.tap2:
        body = _Status(icon: Icons.contactless, busy: true, title: 'Tap again to finish',
            body: 'Hold your phone to the receiver\'s phone once more.');
        break;
      case _Tx.done:
        body = _Status(icon: Icons.check_circle, color: Colors.green.shade600, title: 'Sent ${naira(_kobo)}',
            body: 'To $_merchant, offline. It settles when either phone syncs.');
        break;
      case _Tx.failed:
        body = _Status(icon: Icons.error, color: Theme.of(context).colorScheme.error, title: 'Payment failed',
            body: _reason);
        break;
    }
    return Padding(
      padding: const EdgeInsets.all(24),
      child: Column(mainAxisSize: MainAxisSize.min, children: [
        body,
        const SizedBox(height: 20),
        TextButton(
          onPressed: () => Navigator.pop(context),
          child: Text(_step == _Tx.done || _step == _Tx.failed ? 'Done' : (_step == _Tx.confirm ? 'Decline' : 'Cancel')),
        ),
      ]),
    );
  }
}
