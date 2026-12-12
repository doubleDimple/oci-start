using System.Net;
using System.Text.Json;

namespace OciStart.Core;

public sealed class SecurityQuestionChallengeException : Exception
{
    public string Question { get; }
    public int RemainingAttempts { get; }

    public SecurityQuestionChallengeException(string message, string question, int remainingAttempts)
        : base(message)
    {
        Question = question;
        RemainingAttempts = remainingAttempts;
    }
}

public sealed class TenancyGateRequiredException : Exception
{
    public TenancyGateRequiredException(string message) : base(message) { }
}

/// <summary>Login / logout / session probe — align Mac AuthService.</summary>
public sealed class AuthService
{
    private readonly ApiClient _api = ApiClient.Shared;

    public sealed class LoginResult
    {
        public bool? Success { get; set; }
        public string? RedirectUrl { get; set; }
        public string? Message { get; set; }
    }

    public Task<ApiClient.LoginBootstrap> GetBootstrapAsync(CancellationToken ct = default) =>
        _api.GetLoginBootstrapAsync(ct);

    public async Task VerifyTenancyAsync(string tenancyName, CancellationToken ct = default)
    {
        var normalized = (tenancyName ?? "").Trim();
        if (string.IsNullOrEmpty(normalized))
            throw ApiError.Server("请输入云账户（租户）名称。");
        try
        {
            var raw = await _api.PostJsonAsync("/api/auth/verify-tenancy", new { tenancyName = normalized }, ct: ct)
                .ConfigureAwait(false);
            var body = JsonUtil.Obj(raw);
            if (body == null || !JsonUtil.Bool(body, "success") || !JsonUtil.Bool(body, "verified"))
                throw ApiError.Server(JsonUtil.Str(body ?? new(), "message") is { Length: > 0 } msg ? msg : "租户名称校验失败");
        }
        catch (Exception ex) when (ex is not SecurityQuestionChallengeException)
        {
            await ThrowIfSecurityQuestionLockedAsync(ex, ct).ConfigureAwait(false);
            throw;
        }
    }

    public async Task VerifySecurityQuestionAsync(string answer, CancellationToken ct = default)
    {
        var normalized = (answer ?? "").Trim();
        if (string.IsNullOrEmpty(normalized))
            throw ApiError.Server("请输入自定义安全问题答案。");
        var raw = await _api.PostJsonAsync("/api/auth/verify-security-question", new { answer = normalized }, ct: ct)
            .ConfigureAwait(false);
        var body = JsonUtil.Obj(raw);
        if (body == null || !JsonUtil.Bool(body, "success") || !JsonUtil.Bool(body, "unlocked"))
            throw ApiError.Server(JsonUtil.Str(body ?? new(), "message") is { Length: > 0 } msg ? msg : "安全问题答案错误");
    }

    public async Task LoginAsync(
        string username,
        string password,
        string? verificationCode = null,
        string? mfaCode = null,
        bool rememberMe = true,
        string? tenancyName = null,
        CancellationToken ct = default)
    {
        var config = await _api.GetLoginBootstrapAsync(ct).ConfigureAwait(false);
        if (config.LoginBlocked)
            throw ApiError.Server(string.IsNullOrWhiteSpace(config.LoginBlockedMessage) ? "本站登录入口已暂时封禁。" : config.LoginBlockedMessage);
        if (config.SecurityQuestionRequired)
            throw new SecurityQuestionChallengeException(
                "登录验证失败次数已达上限，请先回答自定义安全问题以解除锁定。",
                config.SecurityQuestion,
                config.SecurityQuestionRemainingAttempts);
        if (config.TenancyGateEnabled && !config.TenancyVerified)
        {
            if (string.IsNullOrWhiteSpace(tenancyName))
                throw new TenancyGateRequiredException("请先完成云账户（租户）名称校验。");
            await VerifyTenancyAsync(tenancyName!, ct).ConfigureAwait(false);
            config = await _api.GetLoginBootstrapAsync(ct).ConfigureAwait(false);
        }
        if (config.TurnstileEnabled)
            throw ApiError.Server("服务器已启用人机验证，请在浏览器中登录。");
        string encrypted;
        if (config.PublicKey != null)
            encrypted = RsaHelper.Encrypt(password, config.PublicKey)
                ?? throw ApiError.Server("登录公钥无效，请重试。");
        else if (config.UsesLegacyHtml)
            encrypted = password;
        else
            throw ApiError.InvalidResponse();

        var fields = new Dictionary<string, string>
        {
            ["username"] = username,
            ["password"] = encrypted,
            ["remember-me"] = rememberMe ? "true" : "false"
        };
        if (!string.IsNullOrWhiteSpace(verificationCode))
            fields["verificationCode"] = verificationCode!;
        if (!string.IsNullOrWhiteSpace(mfaCode))
            fields["mfaCode"] = mfaCode!;

        var (data, status) = await _api.PostFormAsync("/perform_login", fields, ct).ConfigureAwait(false);
        if ((int)status == 423)
        {
            var body = JsonUtil.Obj(data);
            if (body != null && JsonUtil.Bool(body, "securityQuestionRequired"))
            {
                throw new SecurityQuestionChallengeException(
                    JsonUtil.Str(body, "message") is { Length: > 0 } m ? m : "请先回答自定义安全问题以解除锁定。",
                    JsonUtil.Str(body, "securityQuestion"),
                    JsonUtil.Int(body, "remainingAttempts"));
            }
        }
        if (status == HttpStatusCode.Unauthorized)
        {
            var partial = JsonUtil.Deserialize<LoginResult>(data);
            var errMsg = partial?.Message ?? "用户名或密码错误";
            var latest = await TryGetBootstrapAsync(ct).ConfigureAwait(false);
            if (latest?.SecurityQuestionRequired == true)
                throw new SecurityQuestionChallengeException(errMsg, latest.SecurityQuestion, latest.SecurityQuestionRemainingAttempts);
            throw ApiError.Server(errMsg);
        }

        if ((int)status is < 200 or >= 300)
        {
            var body = JsonUtil.Obj(data);
            var msg = body != null && JsonUtil.Str(body, "message") is { Length: > 0 } m ? m : $"登录失败 HTTP {(int)status}";
            throw ApiError.Server(msg);
        }

        if (data.Length == 0) return;

        var result = JsonUtil.Deserialize<LoginResult>(data);
        if (result?.Success == false)
            throw ApiError.Server(result.Message ?? "登录失败");
    }

    private async Task ThrowIfSecurityQuestionLockedAsync(Exception original, CancellationToken ct)
    {
        var latest = await TryGetBootstrapAsync(ct).ConfigureAwait(false);
        if (latest?.SecurityQuestionRequired == true)
        {
            throw new SecurityQuestionChallengeException(
                original is ApiError ae ? ae.Message : original.Message,
                latest.SecurityQuestion,
                latest.SecurityQuestionRemainingAttempts);
        }
    }

    private async Task<ApiClient.LoginBootstrap?> TryGetBootstrapAsync(CancellationToken ct)
    {
        try { return await _api.GetLoginBootstrapAsync(ct).ConfigureAwait(false); }
        catch { return null; }
    }

    public async Task LogoutAsync(CancellationToken ct = default)
    {
        try
        {
            await _api.GetHtmlAsync("/logout", ct).ConfigureAwait(false);
        }
        catch
        {
            // best-effort
        }
        finally
        {
            _api.ClearCookies();
        }
    }

    public async Task<bool> ValidateSessionAsync(CancellationToken ct = default)
    {
        try
        {
            var data = await _api.GetJsonAsync("/api/userInfo", ct: ct).ConfigureAwait(false);
            var body = JsonUtil.Obj(data);
            if (body == null || !body.TryGetValue("success", out var success)
                || success.ValueKind != JsonValueKind.True || JsonUtil.Int(body, "code") != 200
                || !body.TryGetValue("data", out var user) || user.ValueKind != JsonValueKind.Object)
                return false;
            return user.TryGetProperty("username", out var username)
                && username.ValueKind == JsonValueKind.String && !string.IsNullOrWhiteSpace(username.GetString());
        }
        catch
        {
            return false;
        }
    }
}
