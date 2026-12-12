using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using OciStart.Common;
using OciStart.Common.Components;
using OciStart.Core;

namespace OciStart.Features.SecuritySettings;

/// <summary>安全管理 — 对齐 Mac：账号 / Logo / MFA / OAuth / Turnstile.</summary>
public sealed class SecuritySettingsView : UserControl
{
    private readonly PageScaffold _scaffold = new();
    private readonly ApiClient _api = ApiClient.Shared;

    private readonly PasswordBox _curPass = FormFieldFactory.PasswordField();
    private readonly TextBox _newUser = FormFieldFactory.TextField();
    private readonly PasswordBox _newPass = FormFieldFactory.PasswordField();
    private readonly TextBox _logo = FormFieldFactory.TextField();
    private readonly TextBox _loginTenancy = FormFieldFactory.TextField(watermark: "留空即关闭租户门禁");
    private readonly TextBox _tenancyMaxFail = FormFieldFactory.TextField("2");
    private readonly TextBox _credMaxFail = FormFieldFactory.TextField("3");
    private readonly TextBox _questionMaxFail = FormFieldFactory.TextField("3");
    private readonly TextBox _globalLockMaxFail = FormFieldFactory.TextField("3");
    private readonly TextBox _securityQuestion = FormFieldFactory.TextField(watermark: "留空即关闭自定义安全问题");
    private readonly ComboBox _securityQuestionPreset = new()
    {
        Margin = new Thickness(0, 0, 0, 4),
        Padding = new Thickness(8, 6, 8, 6)
    };
    private readonly TextBox _securityAnswer = FormFieldFactory.TextField(watermark: "支持中文；留空则保留原答案");
    private bool _hasSavedSecurityAnswer;
    private bool _updatingQuestionPreset;
    private static readonly string[] SecurityQuestionPresets =
    {
        "我第一只宠物的名字是什么？",
        "我最喜欢的城市是哪里？",
        "我小学班主任的姓氏是什么？",
        "对我最重要的一串纪念数字是什么？",
        "我最常使用的一句专属暗号是什么？"
    };
    private readonly TextBox _mfaIssuer = FormFieldFactory.TextField("OCI-Start Verify");

    private readonly TextBox _ghUser = FormFieldFactory.TextField();
    private readonly TextBox _ghId = FormFieldFactory.TextField();
    private readonly TextBox _ghClientId = FormFieldFactory.TextField();
    private readonly TextBox _ghSecret = FormFieldFactory.TextField();
    private readonly TextBox _ghRedirect = FormFieldFactory.TextField();

    private readonly TextBox _ggEmail = FormFieldFactory.TextField();
    private readonly TextBox _ggClientId = FormFieldFactory.TextField();
    private readonly TextBox _ggSecret = FormFieldFactory.TextField();
    private readonly TextBox _ggRedirect = FormFieldFactory.TextField();

    private readonly TextBox _tsSite = FormFieldFactory.TextField(watermark: "公开 Site Key");
    private readonly TextBox _tsSecret = FormFieldFactory.TextField(watermark: "服务端 Secret Key");

    private ModuleSettingsCard _accountCard = null!, _logoCard = null!, _mfaCard = null!;
    private ModuleSettingsCard _tenancyCard = null!, _loginSecurityCard = null!;
    private ModuleSettingsCard _ghCard = null!, _ggCard = null!;
    private ModuleSettingsCard _tsCard = null!;

    public SecuritySettingsView()
    {
        _scaffold.Title = "安全管理";
        _scaffold.Subtitle = "";
        _scaffold.SetToolbar(FormFieldFactory.Secondary("刷新", async (_, _) => await LoadAsync()));

        var accent = Color.FromRgb(0x3B, 0x82, 0xF6);
        var mfaAccent = Color.FromRgb(0x1A, 0xBC, 0x9C);
        var ghAccent = Color.FromRgb(0x24, 0x29, 0x2E);
        var ggAccent = Color.FromRgb(0x42, 0x85, 0xF4);
        var tsAccent = Color.FromRgb(0xF0, 0x88, 0x1A);

        _accountCard = new ModuleSettingsCard("账号设置", "修改用户名 / 密码", "👤", accent, false);
        _accountCard.SetBody(
            FormFieldFactory.Labeled("当前密码", _curPass),
            FormFieldFactory.Labeled("新用户名（可选）", _newUser),
            FormFieldFactory.Labeled("新密码（可选）", _newPass));
        _accountCard.SetFooter(FormFieldFactory.Primary("保存账号", async (_, _) => await SaveAccountAsync()));

        _logoCard = new ModuleSettingsCard("站点 Logo", "显示名称", "🏷", accent, false);
        _logoCard.SetBody(FormFieldFactory.Labeled("Logo / 站点名", _logo));
        _logoCard.SetFooter(FormFieldFactory.Primary("保存 Logo", async (_, _) => await SaveLogoAsync()));

        _tenancyCard = new ModuleSettingsCard("登录租户门禁", "两步登录校验", "🏢", accent, false, 460);
        _tenancyCard.SetBody(
            FormFieldFactory.Labeled("云账户（租户）名称（留空即关闭）", _loginTenancy),
            new TextBlock
            {
                Text = "2–32 位字母、数字、点、下划线或连字符，以字母或数字开头。",
                TextWrapping = TextWrapping.Wrap,
                FontSize = 11,
                Foreground = (Brush)Application.Current.FindResource("TextSecondaryBrush"),
                Margin = new Thickness(0, 4, 0, 0)
            });
        _tenancyCard.SetFooter(FormFieldFactory.Primary("保存租户门禁", async (_, _) => await SaveLoginTenancyAsync()));

        _securityQuestionPreset.Items.Add("自定义输入（下方自由填写）");
        foreach (var preset in SecurityQuestionPresets)
            _securityQuestionPreset.Items.Add(preset);
        _securityQuestionPreset.SelectedIndex = 0;
        _securityQuestionPreset.SelectionChanged += (_, _) =>
        {
            if (_updatingQuestionPreset) return;
            if (_securityQuestionPreset.SelectedIndex > 0 && _securityQuestionPreset.SelectedItem is string chosen)
                _securityQuestion.Text = chosen;
        };
        _securityQuestion.TextChanged += (_, _) => SyncQuestionPresetSelection();

        _loginSecurityCard = new ModuleSettingsCard("登录保护策略", "全站封禁开关 · 错误阈值 · 密保解锁", "🛡", mfaAccent, true, 520);
        _loginSecurityCard.SetBody(
            FormFieldFactory.Labeled("租户名最大错误次数 (1–20)", _tenancyMaxFail),
            FormFieldFactory.Labeled("用户名/密码最大错误次数 (1–20)", _credMaxFail),
            FormFieldFactory.Labeled("安全问题最大答错次数 (1–10)", _questionMaxFail),
            FormFieldFactory.Labeled("全站封禁失败阈值 (1–50，右上角开关控制全站封禁)", _globalLockMaxFail),
            FormFieldFactory.Labeled("快捷问题模板", _securityQuestionPreset),
            FormFieldFactory.Labeled("自定义安全问题（留空即关闭）", _securityQuestion),
            FormFieldFactory.Labeled("安全问题答案（留空则保留原答案）", _securityAnswer));
        _loginSecurityCard.SetFooter(FormFieldFactory.Primary("保存安全策略", async (_, _) => await SaveLoginSecurityAsync()));

        _mfaCard = new ModuleSettingsCard("MFA", "双因素认证", "🔒", mfaAccent, true);
        _mfaCard.SetBody(FormFieldFactory.Labeled("Issuer", _mfaIssuer));
        _mfaCard.SetFooter(
            FormFieldFactory.Secondary("重新生成密钥", async (_, _) => await RegenMfaAsync()),
            FormFieldFactory.Primary("保存 MFA", async (_, _) => await SaveMfaAsync()));

        _ghCard = new ModuleSettingsCard("GitHub OAuth", "第三方登录", "GH", ghAccent, true, 420);
        _ghCard.SetBody(
            FormFieldFactory.Labeled("用户名", _ghUser),
            FormFieldFactory.Labeled("GitHub ID", _ghId),
            FormFieldFactory.Labeled("Client ID", _ghClientId),
            FormFieldFactory.Labeled("Client Secret", _ghSecret),
            FormFieldFactory.Labeled("Redirect URI", _ghRedirect));
        _ghCard.SetFooter(FormFieldFactory.Primary("保存 GitHub", async (_, _) => await SaveGithubAsync()));

        _ggCard = new ModuleSettingsCard("Google OAuth", "第三方登录", "G", ggAccent, true, 420);
        _ggCard.SetBody(
            FormFieldFactory.Labeled("Email", _ggEmail),
            FormFieldFactory.Labeled("Client ID", _ggClientId),
            FormFieldFactory.Labeled("Client Secret", _ggSecret),
            FormFieldFactory.Labeled("Redirect URI", _ggRedirect));
        _ggCard.SetFooter(FormFieldFactory.Primary("保存 Google", async (_, _) => await SaveGoogleAsync()));

        _tsCard = new ModuleSettingsCard("Cloudflare Turnstile", "登录人机验证", "🛡", tsAccent, true, 420);
        _tsCard.SetBody(
            FormFieldFactory.Labeled("Site Key", _tsSite),
            FormFieldFactory.Labeled("Secret Key", _tsSecret),
            new TextBlock
            {
                Text = "开启后登录页将展示 Turnstile 校验。",
                TextWrapping = TextWrapping.Wrap,
                FontSize = 11,
                Foreground = (Brush)Application.Current.FindResource("TextSecondaryBrush"),
                Margin = new Thickness(0, 4, 0, 0)
            });
        _tsCard.SetFooter(FormFieldFactory.Primary("保存 Turnstile", async (_, _) => await SaveTurnstileAsync()));

        var scroll = new ScrollViewer
        {
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
            Padding = new Thickness(16),
            Content = new StackPanel
            {
                Children =
                {
                    new EqualHeightCardRow(_accountCard, _logoCard),
                    new EqualHeightCardRow(_tenancyCard, _loginSecurityCard, 520),
                    new EqualHeightCardRow(_mfaCard, _ghCard, 420),
                    new EqualHeightCardRow(_ggCard, _tsCard, 420),
                }
            }
        };

        _scaffold.SetBody(scroll);
        Content = _scaffold;
        Loaded += async (_, _) => await LoadAsync();
    }

    private async Task LoadAsync() =>
        await ListPageHelper.SafeLoad(_scaffold, async () =>
        {
            var raw = await _api.GetJsonAsync("/api/system/securitySettingsConfigs").ConfigureAwait(true);
            var root = JsonUtil.Obj(raw) ?? new();
            if (root.TryGetValue("data", out var data) && data.ValueKind == System.Text.Json.JsonValueKind.Object)
                root = JsonUtil.ToDict(data);

            _logo.Text = FirstNonEmpty(
                JsonUtil.Str(root, "siteLogoName"),
                JsonUtil.Str(root, "logoName"));
            _loginTenancy.Text = JsonUtil.Str(root, "loginTenancyName");
            ApplyObj(root, "loginSecurity", ls =>
            {
                _tenancyMaxFail.Text = Math.Max(1, JsonUtil.Int(ls, "tenancyMaxFailures")).ToString();
                _credMaxFail.Text = Math.Max(1, JsonUtil.Int(ls, "credentialMaxFailures")).ToString();
                _questionMaxFail.Text = Math.Max(1, JsonUtil.Int(ls, "securityQuestionMaxFailures")).ToString();
                _loginSecurityCard.IsEnabledToggle = !ls.ContainsKey("globalLockEnabled") || JsonUtil.Bool(ls, "globalLockEnabled");
                _globalLockMaxFail.Text = Math.Max(1, JsonUtil.Int(ls, "globalLockMaxFailures")).ToString();
                _securityQuestion.Text = JsonUtil.Str(ls, "securityQuestion");
                SyncQuestionPresetSelection();
                _hasSavedSecurityAnswer = JsonUtil.Bool(ls, "hasSecurityAnswer");
                _securityAnswer.Text = "";
            });
            if (string.IsNullOrEmpty(_logo.Text) && root.TryGetValue("logo", out var logoEl)
                && logoEl.ValueKind == System.Text.Json.JsonValueKind.Object)
                _logo.Text = JsonUtil.Str(JsonUtil.ToDict(logoEl), "logoName");

            ApplyObj(root, "mfa", m =>
            {
                _mfaCard.IsEnabledToggle = JsonUtil.Bool(m, "enabled");
                var issuer = JsonUtil.Str(m, "issuer");
                if (!string.IsNullOrEmpty(issuer)) _mfaIssuer.Text = issuer;
            });
            ApplyObj(root, "github", m =>
            {
                _ghCard.IsEnabledToggle = JsonUtil.Bool(m, "enabled");
                _ghUser.Text = JsonPage.Pick(m, "userName", "username");
                _ghId.Text = JsonUtil.Str(m, "githubId");
                _ghClientId.Text = JsonUtil.Str(m, "clientId");
                _ghSecret.Text = JsonUtil.Str(m, "clientSecret");
                _ghRedirect.Text = JsonUtil.Str(m, "redirectUri");
            });
            ApplyObj(root, "google", m =>
            {
                _ggCard.IsEnabledToggle = JsonUtil.Bool(m, "enabled");
                _ggEmail.Text = JsonUtil.Str(m, "email");
                _ggClientId.Text = JsonUtil.Str(m, "clientId");
                _ggSecret.Text = JsonUtil.Str(m, "clientSecret");
                _ggRedirect.Text = JsonUtil.Str(m, "redirectUri");
            });
            ApplyObj(root, "turnstile", m =>
            {
                _tsCard.IsEnabledToggle = JsonUtil.Bool(m, "enabled");
                _tsSite.Text = JsonUtil.Str(m, "siteKey");
                _tsSecret.Text = JsonUtil.Str(m, "secretKey");
            });

        });

    private static void ApplyObj(
        Dictionary<string, System.Text.Json.JsonElement> root,
        string key,
        Action<Dictionary<string, System.Text.Json.JsonElement>> fill)
    {
        if (!root.TryGetValue(key, out var el) || el.ValueKind != System.Text.Json.JsonValueKind.Object) return;
        fill(JsonUtil.ToDict(el));
    }

    private static string FirstNonEmpty(params string[] values)
    {
        foreach (var v in values)
            if (!string.IsNullOrEmpty(v)) return v;
        return "";
    }

    private void SyncQuestionPresetSelection()
    {
        _updatingQuestionPreset = true;
        try
        {
            var current = (_securityQuestion.Text ?? "").Trim();
            var idx = Array.IndexOf(SecurityQuestionPresets, current);
            _securityQuestionPreset.SelectedIndex = idx >= 0 ? idx + 1 : 0;
        }
        finally
        {
            _updatingQuestionPreset = false;
        }
    }

    private async Task SaveAccountAsync()
    {
        try
        {
            var body = new Dictionary<string, object?> { ["currentPassword"] = _curPass.Password ?? "" };
            if (!string.IsNullOrWhiteSpace(_newUser.Text)) body["newUsername"] = _newUser.Text.Trim();
            if (!string.IsNullOrEmpty(_newPass.Password)) body["newPassword"] = _newPass.Password;
            var raw = await _api.PostJsonAsync("/api/system/updatePassword", body).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "账号更新失败");
            ToastService.Success("账号已更新");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveLogoAsync()
    {
        try
        {
            var (data, status) = await _api.PostFormAsync("/api/system/settings/logo",
                new Dictionary<string, string> { ["logoName"] = _logo.Text ?? "" }).ConfigureAwait(true);
            if ((int)status is < 200 or >= 300) throw ApiError.Server("保存 Logo 失败");
            ApiClient.EnsureApiOk(data, "保存 Logo 失败");
            ToastService.Success("Logo 已保存");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveLoginTenancyAsync()
    {
        try
        {
            var raw = await _api.PostJsonAsync("/api/system/settings/login-tenancy", new
            {
                tenancyName = (_loginTenancy.Text ?? "").Trim()
            }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "登录租户门禁保存失败");
            ToastService.Success("登录租户门禁已保存");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveLoginSecurityAsync()
    {
        try
        {
            if (!int.TryParse((_tenancyMaxFail.Text ?? "").Trim(), out var tenancyMax) || tenancyMax < 1 || tenancyMax > 20)
                throw ApiError.Server("租户名最大错误次数需在 1–20 之间。");
            if (!int.TryParse((_credMaxFail.Text ?? "").Trim(), out var credMax) || credMax < 1 || credMax > 20)
                throw ApiError.Server("用户名/密码最大错误次数需在 1–20 之间。");
            if (!int.TryParse((_questionMaxFail.Text ?? "").Trim(), out var qMax) || qMax < 1 || qMax > 10)
                throw ApiError.Server("安全问题最大答错次数需在 1–10 之间。");
            if (!int.TryParse((_globalLockMaxFail.Text ?? "").Trim(), out var globalMax) || globalMax < 1 || globalMax > 50)
                throw ApiError.Server("全站封禁阈值需在 1–50 之间。");

            var question = (_securityQuestion.Text ?? "").Trim();
            var answer = (_securityAnswer.Text ?? "").Trim();
            var keepAnswer = !string.IsNullOrEmpty(question) && string.IsNullOrEmpty(answer) && _hasSavedSecurityAnswer;
            if (!string.IsNullOrEmpty(question) && string.IsNullOrEmpty(answer) && !keepAnswer)
                throw ApiError.Server("设置自定义安全问题时，必须同时设置安全问题答案。");

            var raw = await _api.PostJsonAsync("/api/system/settings/login-security", new
            {
                tenancyMaxFailures = tenancyMax,
                credentialMaxFailures = credMax,
                securityQuestionMaxFailures = qMax,
                globalLockEnabled = _loginSecurityCard.IsEnabledToggle != false,
                globalLockMaxFailures = globalMax,
                securityQuestion = question,
                securityAnswer = string.IsNullOrEmpty(question) ? "" : answer,
                keepAnswer
            }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "登录安全策略保存失败");
            _securityAnswer.Password = "";
            ToastService.Success("登录安全策略已保存");
            await LoadAsync();
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveMfaAsync()
    {
        try
        {
            var raw = await _api.PostJsonAsync("/api/system/updateMfaConfig", new
            {
                enabled = _mfaCard.IsEnabledToggle == true,
                issuer = string.IsNullOrWhiteSpace(_mfaIssuer.Text) ? "OCI-Start Verify" : _mfaIssuer.Text.Trim()
            }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "MFA 配置失败");
            ToastService.Success("MFA 已保存");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task RegenMfaAsync()
    {
        try
        {
            var raw = await _api.PostJsonAsync("/api/system/regenerateMfaSecret", new { }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "重新生成失败");
            ToastService.Success("MFA 密钥已重新生成");
            await LoadAsync();
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveGithubAsync()
    {
        try
        {
            var raw = await _api.PostJsonAsync("/api/system/updateGithubConfig", new
            {
                enabled = _ghCard.IsEnabledToggle == true,
                userName = _ghUser.Text ?? "",
                username = _ghUser.Text ?? "",
                githubId = _ghId.Text ?? "",
                clientId = _ghClientId.Text ?? "",
                clientSecret = _ghSecret.Text ?? "",
                redirectUri = _ghRedirect.Text ?? ""
            }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "GitHub 配置失败");
            ToastService.Success("GitHub 已保存");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveGoogleAsync()
    {
        try
        {
            var raw = await _api.PostJsonAsync("/api/system/updateGoogleConfig", new
            {
                enabled = _ggCard.IsEnabledToggle == true,
                email = _ggEmail.Text ?? "",
                clientId = _ggClientId.Text ?? "",
                clientSecret = _ggSecret.Text ?? "",
                redirectUri = _ggRedirect.Text ?? ""
            }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "Google 配置失败");
            ToastService.Success("Google 已保存");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }

    private async Task SaveTurnstileAsync()
    {
        try
        {
            var raw = await _api.PostJsonAsync("/api/system/updateTurnstileConfig", new
            {
                enabled = _tsCard.IsEnabledToggle == true,
                siteKey = _tsSite.Text ?? "",
                secretKey = _tsSecret.Text ?? ""
            }).ConfigureAwait(true);
            ApiClient.EnsureApiOk(raw, "Turnstile 配置更新失败");
            ToastService.Success("Turnstile 已保存");
        }
        catch (Exception ex) { ToastService.Error(ex is ApiError ae ? ae.Message : ex.Message); }
    }


}
