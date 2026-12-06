using System.Text;
using System.Windows;
using System.Windows.Controls;
using BnbLauncher.Models;
using BnbLauncher.ViewModels;

namespace BnbLauncher;

public partial class CommitWindow : Window
{
    private readonly CommitListPayload _payload;

    /// <summary>
    /// 用户在列表里点「Check out」选中的提交；null = 只是关窗（或取消了确认）。
    /// 文案刻意用中性的 checkout：列表里的提交可能比当前装的旧（回退），也可能新
    /// （「本次更新」里的待拉取提交），同一个动作只是"切到这一版"。
    /// 真正的切换不在弹窗里做：它要走主窗口的进度条和日志，而且必须先确认服务已停、
    /// 工作区改动可丢弃。弹窗只负责「问清楚并给出目标」，关掉后由主窗口执行。
    /// </summary>
    public CommitInfo? SwitchTarget { get; private set; }

    public CommitWindow(CommitListPayload payload)
    {
        InitializeComponent();
        _payload = payload;
        DataContext = payload;

        // 有更新时默认看「本次更新」，否则直接展示完整历史；两份列表都不截断。
        SwitchScope(showAll: !payload.ShowScopeSwitch);
    }

    private void OnShowContextClick(object sender, RoutedEventArgs e) => SwitchScope(showAll: false);

    private void OnShowAllClick(object sender, RoutedEventArgs e) => SwitchScope(showAll: true);

    private void SwitchScope(bool showAll)
    {
        if (showAll) _payload.ShowAll();
        else _payload.ShowContext();

        ContextTab.Style = (Style)FindResource(showAll ? "SecondaryButton" : "PrimaryButton");
        AllTab.Style = (Style)FindResource(showAll ? "PrimaryButton" : "SecondaryButton");

        // 换列表后回到顶部，避免停在上一份列表的中间位置
        if (CommitList.HasItems) CommitList.ScrollIntoView(CommitList.Items[0]);
    }

    private void OnSwitchClick(object sender, RoutedEventArgs e)
    {
        if (sender is not Button { Tag: CommitInfo commit }) return;

        var answer = MessageBox.Show(this,
            $"Switch the server source to {commit.ShortSha}?\n\n" +
            $"{commit.Title}\n{commit.Author} · {commit.DateText}\n\n" +
            "• The source switches to this commit (detached HEAD); uncommitted local edits are discarded.\n" +
            "• The server is recompiled from it on the next start, and client resources may need an update.\n" +
            "• The branch is not moved — the latest commit stays one click away on the Source card.",
            "Switch Source", MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No);

        if (answer != MessageBoxResult.Yes) return;

        SwitchTarget = commit;
        // ShowDialog 返回 true，主窗口据此接住目标并执行切换
        DialogResult = true;
    }

    private void OnCloseClick(object sender, RoutedEventArgs e) => Close();

    private void OnCopyClick(object sender, RoutedEventArgs e)
    {
        var sb = new StringBuilder();
        foreach (var commit in _payload.Commits)
        {
            sb.AppendLine($"{commit.ShortSha}  {commit.Title}  ({commit.Author}, {commit.DateText})");
        }

        try
        {
            Clipboard.SetText(sb.ToString());
        }
        catch
        {
            // 剪贴板被占用时忽略
        }
    }
}
