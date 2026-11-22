import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

// UI only. Every command goes to native Kotlin over this channel, and native pushes log lines
// back on the same channel via invokeMethod("log", ...). No crypto, no NFC, no protocol here.
const _channel = MethodChannel('offgridtap/bench');

void main() => runApp(const BenchApp());

class BenchApp extends StatelessWidget {
  const BenchApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'OffGridTap Bench',
      theme: ThemeData(useMaterial3: true, colorSchemeSeed: Colors.teal),
      home: const BenchHome(),
    );
  }
}

class BenchHome extends StatefulWidget {
  const BenchHome({super.key});

  @override
  State<BenchHome> createState() => _BenchHomeState();
}

class _BenchHomeState extends State<BenchHome> {
  final List<String> _log = [];
  final _scroll = ScrollController();

  @override
  void initState() {
    super.initState();
    _channel.setMethodCallHandler((call) async {
      if (call.method == 'log') _append(call.arguments as String);
      return null;
    });
  }

  void _append(String line) {
    final now = TimeOfDay.now();
    setState(() => _log.add(
        '${now.hour.toString().padLeft(2, '0')}:${now.minute.toString().padLeft(2, '0')}  $line'));
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (_scroll.hasClients) _scroll.jumpTo(_scroll.position.maxScrollExtent);
    });
  }

  Future<void> _invoke(String method) async {
    try {
      await _channel.invokeMethod(method);
    } on PlatformException catch (e) {
      _append('error: ${e.message}');
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('OffGridTap Bench')),
      body: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            const Text('Two Android 12+ phones. One serves as the card, the other reads.'),
            const SizedBox(height: 12),
            FilledButton.tonal(onPressed: () => _invoke('nfcCheck'),
                child: const Text('0 · NFC check (run this first)')),
            const SizedBox(height: 8),
            FilledButton(onPressed: () => _invoke('keyTest'),
                child: const Text('1 · StrongBox single-use key')),
            const SizedBox(height: 8),
            FilledButton(onPressed: () => _invoke('cardMode'),
                child: const Text('3 · Act as CARD (serve 3 KB)')),
            const SizedBox(height: 8),
            FilledButton(onPressed: () => _invoke('startReader'),
                child: const Text('4 · Act as READER (read & verify)')),
            const SizedBox(height: 8),
            OutlinedButton(onPressed: () => _invoke('stopReader'),
                child: const Text('Stop reader')),
            const SizedBox(height: 12),
            Expanded(
              child: Container(
                padding: const EdgeInsets.all(8),
                decoration: BoxDecoration(
                  border: Border.all(color: Colors.grey),
                  borderRadius: BorderRadius.circular(8),
                ),
                child: ListView.builder(
                  controller: _scroll,
                  itemCount: _log.length,
                  itemBuilder: (_, i) => Text(_log[i],
                      style: const TextStyle(fontFamily: 'monospace', fontSize: 12)),
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
