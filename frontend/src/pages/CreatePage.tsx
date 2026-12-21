import AppLayout from "@/components/layout/AppLayout";
import MainHeader from "@/components/layout/MainHeader";
import fields from "./WritingFields.module.css";
import TagInput from "@/components/common/TagInput";
import { useNavigate } from "react-router-dom";
import { useRef, useState } from "react";
import { knowpostService, uploadToPresigned, computeSha256 } from "@/services/knowpostService";
import { ApiError } from "@/services/apiClient";
import { resilienceMessage } from "@/services/dispatchMessage";
import { useAuth } from "@/context/AuthContext";
import styles from "./CreatePage.module.css";

const CreatePage = () => {
  const { tokens } = useAuth();
  const navigate = useNavigate();
  const [tags, setTags] = useState<string[]>([]);
  const [title, setTitle] = useState("");
  const [content, setContent] = useState("");
  const [visiblePublic, setVisiblePublic] = useState(true);
  const [summary, setSummary] = useState("");
  const [aiSummaryEnabled, setAiSummaryEnabled] = useState(false);
  const [aiSummaryLoading, setAiSummaryLoading] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [postId, setPostId] = useState<string | null>(null);
  const [previewUrl, setPreviewUrl] = useState<string | null>(null);

  // 图片直传相关
  const fileInputRef = useRef<HTMLInputElement | null>(null);
  const [imageUploading, setImageUploading] = useState(false);
  const [uploadedImgUrls, setUploadedImgUrls] = useState<string[]>([]);
  const MAX_IMAGES = 15;

  const ensureDraft = async (): Promise<string> => {
    if (postId) return postId;
    const resp = await knowpostService.createDraft();
    const idStr = String(resp.id);
    setPostId(idStr);
    setMessage(`草稿已创建：${idStr}`);
    return idStr;
  };

  const handleSelectImages = async (files: FileList | null) => {
    if (!files || files.length === 0) return;
    setError(null);
    setMessage(null);
    setImageUploading(true);
    try {
      const id = await ensureDraft();
      const currentCount = uploadedImgUrls.length;
      const remaining = Math.max(0, MAX_IMAGES - currentCount);
      if (remaining <= 0) {
        setError(`最多可选择 ${MAX_IMAGES} 张图片`);
        return;
      }
      const allSelected = Array.from(files);
      const arr = allSelected.slice(0, remaining);
      for (const f of arr) {
        const match = f.name.match(/\.[^.]+$/);
        const ext = match ? match[0] : ".jpg";
        const contentType = f.type || (ext.toLowerCase() === ".png" ? "image/png" : ext.toLowerCase() === ".svg" ? "image/svg+xml" : "image/jpeg");
        const presign = await knowpostService.presign({
          scene: "knowpost_image",
          postId: id,
          contentType,
          ext
        });
        await uploadToPresigned(presign.putUrl, presign.headers, f);
        const publicUrl = presign.putUrl.split("?")[0];
        setUploadedImgUrls(prev => [...prev, publicUrl]);
      }
      const ignored = allSelected.length - arr.length;
      setMessage(`图片上传成功：${arr.length} 张${ignored > 0 ? `（已超过上限，忽略 ${ignored} 张）` : ""}`);
    } catch (err) {
      const msg = err instanceof Error ? err.message : "图片上传失败";
      setError(msg);
    } finally {
      setImageUploading(false);
    }
  };

  const handlePublish = async () => {
    if (!tokens?.accessToken) {
      setError("发布前请先登录。请复制并保存已经输入的内容。");
      return;
    }
    setMessage(null);
    setError(null);
    if (!title.trim()) {
      setError("请填写标题");
      return;
    }
    if (!content.trim()) {
      setError("请填写内容正文");
      return;
    }
    if (summary.trim().length > 50) {
      setError("摘要不能超过50字");
      return;
    }
    setSubmitting(true);
    try {
      // 1) 创建或复用草稿
      const id = await ensureDraft();

      // 2) 预签名上传正文（将文本作为 Markdown 文件上传）
      const file = new File([content], "content.md", { type: "text/markdown" });
      const size = file.size;
      const sha256 = await computeSha256(file);
      const presign = await knowpostService.presign({
        scene: "knowpost_content",
        postId: id,
        contentType: "text/markdown",
        ext: ".md"
      });
      const { etag } = await uploadToPresigned(presign.putUrl, presign.headers, file);

      // 3) 确认正文
      await knowpostService.confirmContent(id, {
        objectKey: presign.objectKey,
        etag,
        size,
        sha256
      });

      // 4) 生成/使用摘要并保存元数据（标题、标签、摘要等）
      const description = summary.trim();
      await knowpostService.update(id, {
        title: title.trim(),
        tags: tags.length ? tags : undefined,
        imgUrls: uploadedImgUrls.length ? uploadedImgUrls : undefined,
        visible: visiblePublic ? "public" : "private",
        isTop: false,
        description: description || undefined
      });

      // 5) 发布
      await knowpostService.publish(id);
      navigate(`/post/${id}`, { replace: true });
    } catch (err) {
      const msg = err instanceof Error ? err.message : "发布失败";
      setError(msg);
    } finally {
      setSubmitting(false);
    }
  };
  const handleToggleAiSummary = async () => {
    // 切换开关；开启时触发生成
    if (!aiSummaryEnabled) {
      if (!tokens?.accessToken) {
        setError("请先登录以使用 AI 摘要");
        return;
      }
      if (!content.trim()) {
        setError("正文为空，无法生成摘要");
        return;
      }
      setAiSummaryLoading(true);
      setMessage(null);
      setError(null);
      try {
        const resp = await knowpostService.suggestDescription(content, tokens.accessToken);
        const desc = (resp.description ?? "").slice(0, 50);
        setSummary(desc);
        setAiSummaryEnabled(true);
        setMessage("AI 摘要已生成");
      } catch (err) {
        const code = err instanceof ApiError && err.data && typeof err.data === "object" && "code" in err.data
          ? err.data.code : undefined;
        setError(resilienceMessage(code) ?? "暂时无法生成摘要，你可以继续编辑已有内容。");
      } finally {
        setAiSummaryLoading(false);
      }
    } else {
      setAiSummaryEnabled(false);
    }
  };

  return (
    <AppLayout
      header={
        <MainHeader
          headline="写知文"
          subtitle={tokens ? undefined : "请先登录再开始写作。访客输入的内容不会保存。"}
        />
      }
    >
      <div className={styles.formCard}>
        <section className={styles.editor} aria-label="文章编辑">
          <div className={fields.field}>
            <label className={fields.label} htmlFor="title">标题 *</label>
            <input
              id="title" className={styles.titleInput} placeholder="输入文章标题" aria-required="true"
              value={title} onChange={e => setTitle(e.target.value)}
            />
          </div>
          <div className={fields.field}>
            <label className={fields.label} htmlFor="content">正文 *</label>
            <textarea
              id="content" className={styles.bodyInput} placeholder="在这里开始写作…" aria-required="true"
              value={content} onChange={e => setContent(e.target.value)}
            />
          </div>
          <div className={fields.field}>
            <span className={fields.label}>配图 <small className={styles.optional}>可选</small></span>
            <button type="button" className={styles.uploadBox} disabled={!tokens || imageUploading || submitting}
              onClick={() => {
                if (imageUploading || submitting) return;
                if (uploadedImgUrls.length >= MAX_IMAGES) {
                  setError(`最多可选择 ${MAX_IMAGES} 张图片`);
                  return;
                }
                fileInputRef.current?.click();
              }}>
              <span>{imageUploading ? "正在上传…" : "选择图片"}</span>
              <small>JPG / PNG / SVG，单张不超过 5 MB，已选 {uploadedImgUrls.length} / {MAX_IMAGES} 张</small>
            </button>
            <input ref={fileInputRef} type="file" accept="image/*" multiple hidden
              disabled={!tokens || imageUploading || submitting} onChange={e => handleSelectImages(e.target.files)} />
            {uploadedImgUrls.length > 0 && (
              <div className={styles.thumbGrid}>
                {uploadedImgUrls.map((url, idx) => (
                  <button type="button" key={idx} onClick={() => setPreviewUrl(url)} aria-label={`预览配图 ${idx + 1}`}>
                    <img src={url} alt="" className={styles.thumb} />
                  </button>
                ))}
              </div>
            )}
          </div>
        </section>

        <aside className={styles.publishPanel} aria-labelledby="publish-heading">
          <h2 id="publish-heading">发布设置</h2>
          <div className={fields.field}>
            <div className={styles.fieldHeader}>
              <label className={fields.label} htmlFor="summary">摘要</label>
              <button type="button" className={styles.aiToggle} aria-pressed={aiSummaryEnabled}
                aria-label="AI 摘要开关" onClick={handleToggleAiSummary}>
                <span>{aiSummaryLoading ? "生成中…" : "AI 摘要"}</span>
                <span className={`${styles.switch} ${aiSummaryEnabled ? styles.switchOn : ""}`} aria-hidden="true" />
              </button>
            </div>
            <textarea id="summary" className={fields.textarea} rows={4} placeholder="填写 50 字以内的摘要"
              value={summary} onChange={e => setSummary(e.target.value)} />
            <small className={summary.trim().length > 50 ? styles.charCountOver : styles.charCount}>
              {summary.trim().length} / 50
            </small>
          </div>
          <div className={fields.field}>
            <label className={fields.label} htmlFor="tags">标签</label>
            <TagInput id="tags" className={fields.tags} value={tags} onChange={setTags} placeholder="输入标签后按回车" />
          </div>
          <button type="button" className={styles.visibility} role="switch" aria-checked={visiblePublic}
            aria-label="公开文章" onClick={() => setVisiblePublic(prev => !prev)}>
            <span className={fields.label}>可见范围</span>
            <span className={styles.visibilityValue}>
              {visiblePublic ? "公开" : "私密"}
              <span className={`${styles.switch} ${visiblePublic ? styles.switchOn : ""}`} aria-hidden="true" />
            </span>
          </button>
          {error && <div className={styles.error} role="alert">{error}</div>}
          {message && <div className={styles.success} role="status">{message}</div>}
          <button type="button" className={fields.primary} onClick={handlePublish} disabled={submitting || imageUploading}>
            {submitting ? "发布中…" : "发布"}
          </button>
        </aside>
        {previewUrl ? (
          <button type="button" className={styles.previewOverlay} aria-label="关闭图片预览" onClick={() => setPreviewUrl(null)}>
            <img src={previewUrl} className={styles.previewImage} alt="配图预览" />
          </button>
        ) : null}
      </div>
    </AppLayout>
  );
};

export default CreatePage;
