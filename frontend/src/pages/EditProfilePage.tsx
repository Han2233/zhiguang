import { useEffect, useMemo, useRef, useState } from "react";
import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import fields from "./WritingFields.module.css";
import TagInput from "@/components/common/TagInput";
import { useAuth } from "@/context/AuthContext";
import { profileService } from "@/services/profileService";
import { authService } from "@/services/authService";
import type { Gender, ProfileUpdateRequest } from "@/types/profile";
import styles from "./EditProfilePage.module.css";
import { useNavigate } from "react-router-dom";

// 性别文本输入，仅允许“男/女”

const EditProfilePage = () => {
  const { user, tokens, /* refresh, logout, */ reloadUser } = useAuth();
  const navigate = useNavigate();
  const displayName = useMemo(
    () => user?.nickname ?? user?.phone ?? user?.email ?? "知光用户",
    [user]
  );

  const [nickname, setNickname] = useState<string>(user?.nickname ?? "");
  const [bio, setBio] = useState<string>(user?.bio ?? "");
  const [zgId, setZgId] = useState<string>(user?.zhId ?? "");
  const [genderText, setGenderText] = useState<string>("");
  const [genderError, setGenderError] = useState<string>("");
  const [birthday, setBirthday] = useState<string>(user?.birthday ?? "");
  const [school, setSchool] = useState<string>(user?.school ?? "");
  const [phone, setPhone] = useState<string>(user?.phone ?? "");
  const [skills, setSkills] = useState<string[]>(user?.skills ?? []);
  const [isSaving, setIsSaving] = useState<boolean>(false);
  const [saveMessage, setSaveMessage] = useState<string>("");
  const [uploading, setUploading] = useState<boolean>(false);
  const [avatarUrl, setAvatarUrl] = useState<string | null>(user?.avatar ?? null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const onAvatarFileChange = async (e: React.ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    setUploading(true);
    setSaveMessage("");
    try {
      const result = await profileService.uploadAvatar(file);
      setAvatarUrl(result.avatar || null);
      setSaveMessage("头像已更新");
      // 同步更新全局用户信息，刷新右上角头像
      try {
        await reloadUser?.();
      } catch {}
    } catch (error) {
      console.error(error);
      setSaveMessage("头像上传失败，请稍后重试");
    } finally {
      setUploading(false);
    }
  };

  const onAvatarClick = () => {
    fileInputRef.current?.click();
  };

  const onSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setIsSaving(true);
    setSaveMessage("");
    const payload: ProfileUpdateRequest = {};
    if (nickname.trim()) payload.nickname = nickname.trim();
    if (bio.trim()) payload.bio = bio.trim();
    if (zgId.trim()) payload.zgId = zgId.trim();
    const genderNormalized: Gender | undefined =
      genderText === "男" ? "MALE" : genderText === "女" ? "FEMALE" : undefined;
    if (genderNormalized) payload.gender = genderNormalized;
    if (birthday.trim()) payload.birthday = birthday.trim();
    if (school.trim()) payload.school = school.trim();
    if (phone.trim()) payload.phone = phone.trim();
    if (skills.length > 0) payload.tagJson = JSON.stringify(skills);

    try {
      await profileService.update(payload);
      setSaveMessage("资料已保存");
      // 保存成功后，同步更新全局用户信息，返回“我的”页面可立即看到最新数据
      try {
        await reloadUser?.();
      } catch {}
    } catch (error) {
      console.error(error);
      setSaveMessage("保存失败，请稍后重试");
    } finally {
      setIsSaving(false);
    }
  };

  const avatarInitial = (displayName.trim().charAt(0) || "知").toUpperCase();

  // 进入页面时请求 auth/me，预填表单；带取消标记避免登出后回写旧数据
  useEffect(() => {
    let cancelled = false;
    const run = async () => {
      try {
        if (!tokens?.accessToken) return;
        const current = await authService.fetchCurrentUser(tokens.accessToken);
        if (cancelled) return;
        setNickname(current.nickname ?? "");
        setBio(current.bio ?? "");
        setZgId(current.zhId ?? "");
        setPhone(current.phone ?? "");
        setSchool(current.school ?? "");
        setBirthday(current.birthday ?? "");
        setAvatarUrl(current.avatar || null);
        if (current.gender === "MALE") setGenderText("男");
        else if (current.gender === "FEMALE") setGenderText("女");
        else setGenderText("");
        setGenderError("");
        if (Array.isArray(current.skills)) setSkills(current.skills);
        else if (typeof current.tagJson === "string") {
          try {
            const parsed = JSON.parse(current.tagJson);
            if (Array.isArray(parsed)) {
              setSkills(parsed.filter((x) => typeof x === "string"));
            }
          } catch (e) {
            console.warn("解析 tagJson 失败", e);
          }
        }
      } catch (error) {
        console.error("获取当前用户失败", error);
      }
    };
    void run();
    return () => { cancelled = true; };
    // 仅在进入页面时或令牌变化时触发
  }, [tokens?.accessToken]);

  // 退出登录时立刻清空本地个人信息状态，避免残留显示
  useEffect(() => {
    if (!tokens?.accessToken || !user) {
      setNickname("");
      setBio("");
      setZgId("");
      setGenderText("");
      setGenderError("");
      setBirthday("");
      setSchool("");
      setPhone("");
      setSkills([]);
      setAvatarUrl(null);
    }
  }, [tokens?.accessToken, user]);

  return (
    <AppLayout
      variant="cardless"
      header={
        <MainHeader
          headline="编辑个人资料"
        />
      }
    >
      <form className={styles.pageCard} onSubmit={onSubmit}>
        <div className={styles.grid}>
          <div className={styles.avatarPanel}>
            <span className={fields.label}>头像</span>
            <button type="button" className={styles.avatarButton} onClick={onAvatarClick}>
              <span className={styles.avatarPreview}>
                {avatarUrl ? <img src={avatarUrl} alt="" className={styles.avatarImg} /> : avatarInitial}
              </span>
              <span>{uploading ? "上传中…" : "更换头像"}</span>
            </button>
            <input ref={fileInputRef} id="avatar" type="file" accept="image/*" onChange={onAvatarFileChange} hidden />
          </div>

          <div className={styles.fieldGroup}>
            <div className={fields.field}>
              <label className={fields.label} htmlFor="nickname">昵称</label>
              <input id="nickname" className={fields.input} value={nickname} onChange={e => setNickname(e.target.value)} placeholder="填写你的昵称" />
            </div>
            <div className={fields.field}>
              <label className={fields.label} htmlFor="phone">手机</label>
              <input id="phone" className={fields.input} value={phone} onChange={e => setPhone(e.target.value)} placeholder="填写手机号" />
            </div>
            <div className={fields.field}>
              <label className={fields.label} htmlFor="zgId">知光 ID</label>
              <input id="zgId" className={fields.input} value={zgId} onChange={e => setZgId(e.target.value)} placeholder="填写知光 ID" />
            </div>
            <div className={fields.field}>
              <label className={fields.label} htmlFor="gender">性别</label>
              <input
                id="gender"
                className={fields.input}
                value={genderText}
                onChange={e => {
                  const val = e.target.value.trim();
                  setGenderText(val);
                  if (!val || val === "男" || val === "女") {
                    setGenderError("");
                  } else {
                    setGenderError("性别仅支持“男”或“女”");
                  }
                }}
                placeholder="请输入 男 或 女"
              />
              {genderError ? <span className={styles.errorMessage}>{genderError}</span> : null}
            </div>
            <div className={fields.field}>
              <label className={fields.label} htmlFor="birthday">生日</label>
              <input id="birthday" className={fields.input} type="date" value={birthday} onChange={e => setBirthday(e.target.value)} />
            </div>
            <div className={fields.field}>
              <label className={fields.label} htmlFor="school">学校/机构</label>
              <input id="school" className={fields.input} value={school} onChange={e => setSchool(e.target.value)} placeholder="填写你的所在学校或机构" />
            </div>
            <div className={`${fields.field} ${styles.fullWidth}`}>
              <label className={fields.label} htmlFor="skills">擅长领域</label>
              <TagInput className={fields.tags} id="skills" value={skills} onChange={setSkills} placeholder="输入标签后按回车" />
            </div>
            <div className={`${fields.field} ${styles.fullWidth}`}>
              <label className={fields.label} htmlFor="bio">个人简介</label>
              <textarea id="bio" className={fields.textarea} value={bio} onChange={e => setBio(e.target.value)} placeholder="介绍一下自己" />
            </div>
          </div>
        </div>

        <div className={styles.actions}>
          {saveMessage && <span className={styles.saveMessage} role="status">{saveMessage}</span>}
          <button type="button" className="ghost-button" onClick={() => navigate("/profile")}>返回</button>
          <button type="submit" className={fields.primary} disabled={isSaving}>
            {isSaving ? "保存中…" : "保存修改"}
          </button>
        </div>
      </form>
    </AppLayout>
  );
};

export default EditProfilePage;