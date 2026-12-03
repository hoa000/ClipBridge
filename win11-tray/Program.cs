using ClipBridge.Win.Core;
using Windows.ApplicationModel;
using Windows.ApplicationModel.Activation;
using Windows.ApplicationModel.DataTransfer;
using Windows.Storage;

namespace ClipBridge.Win;

internal static class Program
{
    [STAThread]
    private static void Main(string[] args)
    {
        // 1. 检查是否由 Win11 原生「共享」弹窗（Share Target）唤起
        if (TryHandleWin11ShareTarget())
        {
            return;
        }

        // 2. 检查是否由资源管理器右键菜单或「发送到」传入待发送文件
        var filesToSend = ParseSendArgs(args);
        if (filesToSend.Count > 0)
        {
            if (!LocalIpcServer.TrySendFilesToRunningInstance(filesToSend))
            {
                MessageBox.Show(
                    "ClipBridge 托盘程序尚未运行，请先启动 ClipBridge 并确保手机已连接同一 Wi-Fi。",
                    "ClipBridge",
                    MessageBoxButtons.OK,
                    MessageBoxIcon.Information);
            }
            return;
        }

        // 3. 常规单实例托盘常驻模式
        using var mutex = new Mutex(true, "ClipBridgeWinSingleInstance", out bool createdNew);
        if (!createdNew) return;

        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (_, e) => AppLogger.LogError("Application.ThreadException", e.Exception);
        AppDomain.CurrentDomain.UnhandledException += (_, e) =>
            AppLogger.LogError("AppDomain.UnhandledException", e.ExceptionObject as Exception);
        TaskScheduler.UnobservedTaskException += (_, e) =>
        {
            AppLogger.LogError("TaskScheduler.UnobservedTaskException", e.Exception);
            e.SetObserved();
        };

        try
        {
            ApplicationConfiguration.Initialize();
            if (SynchronizationContext.Current == null)
            {
                SynchronizationContext.SetSynchronizationContext(new WindowsFormsSynchronizationContext());
            }

            Application.Run(new TrayApplicationContext());
        }
        catch (Exception ex)
        {
            AppLogger.LogError("Main", ex);
            MessageBox.Show(
                $"ClipBridge 启动失败：{ex.Message}\n详情已写入：{AppLogger.LogFilePath}",
                "ClipBridge 错误",
                MessageBoxButtons.OK,
                MessageBoxIcon.Error);
        }
    }

    private static List<string> ParseSendArgs(string[] args)
    {
        var files = new List<string>();
        if (args.Length == 0) return files;

        var startIndex = args[0].Equals("--send", StringComparison.OrdinalIgnoreCase) ? 1 : 0;
        for (int i = startIndex; i < args.Length; i++)
        {
            var candidate = args[i].Trim().Trim('"');
            if (!string.IsNullOrWhiteSpace(candidate) && File.Exists(candidate))
            {
                files.Add(candidate);
            }
        }
        return files;
    }

    private static bool TryHandleWin11ShareTarget()
    {
        try
        {
            var activatedArgs = AppInstance.GetActivatedEventArgs();
            if (activatedArgs is not IShareTargetActivatedEventArgs shareArgs)
            {
                return false;
            }

            var shareOp = shareArgs.ShareOperation;
            try
            {
                if (shareOp.Data.Contains(StandardDataFormats.StorageItems))
                {
                    var items = shareOp.Data.GetStorageItemsAsync().AsTask().GetAwaiter().GetResult();
                    var paths = new List<string>();
                    foreach (var item in items)
                    {
                        if (item is StorageFile file)
                        {
                            if (!string.IsNullOrWhiteSpace(file.Path) && File.Exists(file.Path))
                            {
                                paths.Add(file.Path);
                            }
                            else
                            {
                                var tempDir = Path.Combine(Path.GetTempPath(), "ClipBridgeShare");
                                Directory.CreateDirectory(tempDir);
                                var targetFolder = StorageFolder.GetFolderFromPathAsync(tempDir).AsTask().GetAwaiter().GetResult();
                                var copied = file.CopyAsync(targetFolder, file.Name, NameCollisionOption.GenerateUniqueName)
                                    .AsTask().GetAwaiter().GetResult();
                                if (!string.IsNullOrWhiteSpace(copied.Path))
                                {
                                    paths.Add(copied.Path);
                                }
                            }
                        }
                    }

                    if (paths.Count > 0)
                    {
                        LocalIpcServer.TrySendFilesToRunningInstance(paths);
                    }
                }
                else if (shareOp.Data.Contains(StandardDataFormats.Text))
                {
                    var text = shareOp.Data.GetTextAsync().AsTask().GetAwaiter().GetResult();
                    if (!string.IsNullOrWhiteSpace(text))
                    {
                        LocalIpcServer.TrySendTextToRunningInstance(text);
                    }
                }
            }
            catch (Exception ex)
            {
                AppLogger.LogError("Program.TryHandleWin11ShareTarget", ex);
            }
            finally
            {
                try { shareOp.ReportCompleted(); } catch { }
            }

            return true;
        }
        catch
        {
            // 非包身份启动（普通绿色 exe 启动）会抛出 COMException，忽略并走正常启动流程
            return false;
        }
    }
}
