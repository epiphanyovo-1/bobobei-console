// 仅供真机验收：在带蓝牙的 Windows 电脑上模拟一台啵啵贝 Pro 外设。
// 广播自定义 128-bit 服务 ee01，提供 ee03 写入特征 / ee02 通知特征；
// Android 主 App 扫描到「SOSEXY（服务匹配）」并连接后，本程序解析收到的 12 字节帧，
// 更新三路强度，并在电脑上提供实时监视网页：http://127.0.0.1:8790/
//
// 需要：Windows 10 2004+、支持 BLE 外设角色的蓝牙适配器、.NET 8 SDK。
// 运行：dotnet run -c Release
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text;
using System.Text.Json;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Foundation;
using Windows.Storage.Streams;

internal static class Program
{
    private static readonly Guid ServiceUuid = Guid.Parse("0000ee01-0000-1000-8000-00805f9b34fb");
    private static readonly Guid WriteUuid = Guid.Parse("0000ee03-0000-1000-8000-00805f9b34fb");
    private static readonly Guid NotifyUuid = Guid.Parse("0000ee02-0000-1000-8000-00805f9b34fb");
    private static readonly string[] MotorNames = { "suction", "vibration", "electric" };
    private static readonly int[] Levels = new int[3];

    private const int HttpPort = 8790;
    // App 每 10 秒保活一次（含三路 0），15 秒没有 GATT 写入就认为客户端已断开。
    private const double ConnectedThresholdSeconds = 15.0;

    private static readonly object StateLock = new();
    private static GattLocalCharacteristic _notifyChar;
    private static int _frames;
    private static DateTime _lastWriteUtc = DateTime.MinValue;
    private static DateTime _lastFrameUtc = DateTime.MinValue;
    private static bool _advertising;
    private static string _lastRawHex = "";
    private static int _lastMotor = -1;
    private static int _lastLevel;
    private static int _batteryLevel = 75;
    private static string _dashboardHtml = "<h1>虚拟啵啵贝</h1><p>未找到 web/index.html</p>";

    private static async Task<int> Main()
    {
        Console.OutputEncoding = System.Text.Encoding.UTF8;
        Console.WriteLine("Windows 虚拟啵啵贝（BLE 外设 + 电脑端实时监视网页）");

        var htmlPath = Path.Combine(AppContext.BaseDirectory, "web", "index.html");
        if (File.Exists(htmlPath))
        {
            _dashboardHtml = File.ReadAllText(htmlPath, Encoding.UTF8);
        }
        else
        {
            Console.WriteLine("警告：未找到 web/index.html，将使用占位页面");
        }

        try
        {
            var create = await GattServiceProvider.CreateAsync(ServiceUuid);
            if (create.Error != BluetoothError.Success)
            {
                Console.WriteLine($"GattServiceProvider.CreateAsync 失败: {create.Error}");
                return 1;
            }
            var provider = create.ServiceProvider;
            var writeParams = new GattLocalCharacteristicParameters
            {
                CharacteristicProperties = GattCharacteristicProperties.Write | GattCharacteristicProperties.WriteWithoutResponse,
                UserDescription = "SOSEXY motor control (12-byte frames)",
            };
            var writeResult = await provider.Service.CreateCharacteristicAsync(WriteUuid, writeParams);
            if (writeResult.Error != BluetoothError.Success)
            {
                Console.WriteLine($"创建写特征失败: {writeResult.Error}");
                return 1;
            }
            var writeChar = writeResult.Characteristic;
            writeChar.WriteRequested += OnWriteRequested;

            var notifyParams = new GattLocalCharacteristicParameters
            {
                CharacteristicProperties = GattCharacteristicProperties.Notify | GattCharacteristicProperties.Read,
                UserDescription = "SOSEXY status notify",
            };
            var notifyResult = await provider.Service.CreateCharacteristicAsync(NotifyUuid, notifyParams);
            if (notifyResult.Error != BluetoothError.Success)
            {
                Console.WriteLine($"创建通知特征失败: {notifyResult.Error}");
                return 1;
            }
            _notifyChar = notifyResult.Characteristic;
            _notifyChar.SubscribedClientsChanged += OnSubscribedClientsChanged;

            provider.AdvertisementStatusChanged += (p, args) =>
            {
                lock (StateLock)
                {
                    _advertising = p.AdvertisementStatus.ToString() == "Started";
                }
                Console.WriteLine($"广告状态变化: {args?.Error}  (Status={p.AdvertisementStatus})");
            };
            var advParams = new GattServiceProviderAdvertisingParameters
            {
                IsConnectable = true,
                IsDiscoverable = true,
            };
            provider.StartAdvertising(advParams);

            _ = Task.Run(RunHttpServerAsync);
            Console.WriteLine($"正在广播服务 {ServiceUuid}（如配对/系统弹窗请允许）… Ctrl+C 退出");
            Console.WriteLine($"电脑端虚拟啵啵贝网页: http://127.0.0.1:{HttpPort}/");

            await Task.Delay(Timeout.Infinite);
            return 0;
        }
        catch (Exception ex)
        {
            Console.WriteLine("启动失败: " + ex);
            return 1;
        }
    }

    private static async void OnWriteRequested(GattLocalCharacteristic sender, GattWriteRequestedEventArgs args)
    {
        try
        {
            var request = await args.GetRequestAsync();
            var bytes = new byte[request.Value.Length];
            using (var reader = DataReader.FromBuffer(request.Value))
            {
                reader.ReadBytes(bytes);
            }

            // 先应答（Android 的 GATT 写操作是串行的），再做解析/记录/输出；
            // 这样控制台打印较慢时也不会让手机端写超时。
            if (request.Option == GattWriteOption.WriteWithResponse)
            {
                try
                {
                    request.Respond();
                }
                catch (Exception ex)
                {
                    Console.WriteLine("Respond 失败: " + ex.Message);
                }
            }

            var hex = BitConverter.ToString(bytes).Replace("-", " ");
            int motor = -1;
            int level = 0;
            bool standard = bytes.Length == 12 && bytes[0] == 0x01 && bytes[1] == 0x01 && bytes[11] == 0x01;
            int mode1 = 0, mode2 = 0;
            if (standard)
            {
                mode1 = bytes[5];
                level = bytes[7];
                mode2 = bytes[9];
                motor = (mode1, mode2) switch
                {
                    (0x07, 0x08) => 0,
                    (0x01, 0x02) => 1,
                    (0x03, 0x04) => 2,
                    _ => -1,
                };
            }

            var now = DateTime.UtcNow;
            int frameNo;
            int l0, l1, l2;
            lock (StateLock)
            {
                _lastWriteUtc = now;
                _lastRawHex = hex;
                if (standard && motor >= 0)
                {
                    Levels[motor] = level;
                    _frames++;
                    _lastFrameUtc = now;
                    _lastMotor = motor;
                    _lastLevel = level;
                }
                frameNo = _frames;
                l0 = Levels[0];
                l1 = Levels[1];
                l2 = Levels[2];
            }

            if (standard && motor >= 0)
            {
                Console.WriteLine($"[{DateTime.Now:HH:mm:ss.fff}] RX #{frameNo} {MotorNames[motor]}={level}  levels={l0}/{l1}/{l2}  raw=[{hex}]");
            }
            else if (standard)
            {
                Console.WriteLine($"[{DateTime.Now:HH:mm:ss.fff}] RX unknown mode {mode1:X2}/{mode2:X2} level={level} raw=[{hex}]");
            }
            else
            {
                Console.WriteLine($"[{DateTime.Now:HH:mm:ss.fff}] RX non-standard ({bytes.Length} bytes) [{hex}]");
            }
        }
        catch (Exception ex)
        {
            Console.WriteLine("解析写入失败: " + ex.Message);
        }
    }

    // 订阅后按《open-bobo》协议发一帧电量状态（2A 01 00 01 00 05 11 4B）；
    // 3 秒后再发一次不同数值，便于验收端确认电量是实时更新而不是静态。
    private static async void OnSubscribedClientsChanged(GattLocalCharacteristic sender, object args)
    {
        try
        {
            bool hasClient = false;
            foreach (var _ in sender.SubscribedClients) { hasClient = true; break; }
            if (!hasClient) return;
            await Task.Delay(600);
            _batteryLevel = 75;
            await SendBatteryAsync(sender, _batteryLevel);
            await Task.Delay(3000);
            _batteryLevel = 42;
            await SendBatteryAsync(sender, _batteryLevel);
        }
        catch (Exception ex)
        {
            Console.WriteLine("发送电量通知失败: " + ex.Message);
        }
    }

    private static async Task SendBatteryAsync(GattLocalCharacteristic ch, int pct)
    {
        byte[] data = new byte[] { 0x2A, 0x01, 0x00, 0x01, 0x00, 0x05, 0x11, (byte)pct };
        var writer = new DataWriter();
        writer.WriteBytes(data);
        await ch.NotifyValueAsync(writer.DetachBuffer());
        Console.WriteLine($"电量状态通知: {pct}%");
    }

    // ------------------------------------------------------------------ 电脑端实时监视网页（无第三方依赖）
    private static async Task RunHttpServerAsync()
    {
        try
        {
            var listener = new TcpListener(IPAddress.Loopback, HttpPort);
            listener.Start();
            while (true)
            {
                var client = await listener.AcceptTcpClientAsync();
                _ = Task.Run(() => HandleHttpClientAsync(client));
            }
        }
        catch (Exception ex)
        {
            Console.WriteLine("电脑端网页服务启动失败: " + ex.Message);
        }
    }

    private static async Task HandleHttpClientAsync(TcpClient client)
    {
        using (client)
        {
            try
            {
                client.ReceiveTimeout = 2000;
                client.SendTimeout = 2000;
                using var stream = client.GetStream();
                var buffer = new byte[4096];
                int read = await stream.ReadAsync(buffer, 0, buffer.Length);
                if (read <= 0) return;

                var requestText = Encoding.ASCII.GetString(buffer, 0, read);
                var firstLine = requestText.Split('\n')[0].Trim();
                var parts = firstLine.Split(' ');
                var path = parts.Length > 1 ? parts[1].Split('?')[0] : "/";

                int status = 200;
                string contentType = "text/plain; charset=utf-8";
                byte[] body;
                if (path == "/" || path == "/index.html")
                {
                    body = Encoding.UTF8.GetBytes(_dashboardHtml);
                    contentType = "text/html; charset=utf-8";
                }
                else if (path == "/api/state")
                {
                    body = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(BuildState()));
                    contentType = "application/json; charset=utf-8";
                }
                else if (path == "/favicon.ico")
                {
                    status = 204;
                    body = Array.Empty<byte>();
                    contentType = "image/x-icon";
                }
                else
                {
                    status = 404;
                    body = Encoding.UTF8.GetBytes("Not found");
                    contentType = "text/plain; charset=utf-8";
                }

                var reason = status == 200 ? "OK" : status == 204 ? "No Content" : "Not Found";
                var header = $"HTTP/1.1 {status} {reason}\r\n" +
                             $"Content-Type: {contentType}\r\n" +
                             $"Content-Length: {body.Length}\r\n" +
                             "Cache-Control: no-store, max-age=0\r\n" +
                             "Access-Control-Allow-Origin: *\r\n" +
                             "Connection: close\r\n\r\n";
                var headBytes = Encoding.ASCII.GetBytes(header);
                await stream.WriteAsync(headBytes, 0, headBytes.Length);
                if (body.Length > 0) await stream.WriteAsync(body, 0, body.Length);
                await stream.FlushAsync();
            }
            catch (Exception)
            {
                // 浏览器快速轮询时可能提前断开连接，忽略单个请求的异常。
            }
        }
    }

    private static object BuildState()
    {
        var now = DateTime.UtcNow;
        bool advertising;
        double? lastWriteAgo = null;
        double? lastFrameAgo = null;
        int[] levels;
        int frameCount;
        int lastMotor;
        int lastLevel;
        string lastRaw;
        lock (StateLock)
        {
            advertising = _advertising;
            if (_lastWriteUtc != DateTime.MinValue)
            {
                lastWriteAgo = Math.Round(Math.Max(0, (now - _lastWriteUtc).TotalSeconds), 1);
            }
            if (_lastFrameUtc != DateTime.MinValue)
            {
                lastFrameAgo = Math.Round(Math.Max(0, (now - _lastFrameUtc).TotalSeconds), 1);
            }
            levels = new[] { Levels[0], Levels[1], Levels[2] };
            frameCount = _frames;
            lastMotor = _lastMotor;
            lastLevel = _lastLevel;
            lastRaw = _lastRawHex;
        }

        bool connected = lastWriteAgo.HasValue && lastWriteAgo.Value <= ConnectedThresholdSeconds;
        return new
        {
            connected,
            connection = connected ? "connected" : "waiting",
            advertising,
            levels = new { suction = levels[0], vibration = levels[1], electric = levels[2] },
            lastWriteAgoSec = lastWriteAgo,
            lastFrameAgoSec = lastFrameAgo,
            frameCount,
            lastMotor = lastMotor >= 0 && lastMotor < MotorNames.Length ? MotorNames[lastMotor] : null,
            lastLevel,
            lastRaw,
            thresholdSec = ConnectedThresholdSeconds,
            deviceName = $"{Environment.MachineName} 虚拟啵啵贝",
            serviceUuid = ServiceUuid.ToString(),
            serverTime = DateTime.Now.ToString("HH:mm:ss"),
            httpPort = HttpPort,
        };
    }
}
