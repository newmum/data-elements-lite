import request from "@/utils/request";

// 操作桶默认为 attachment
const FileAPI = {
  /** 上传文件 （传入 FormData，上传进度回调） */
  upload(formData: FormData, onProgress?: (percent: number) => void) {
    return request<any, FileInfo>({
      url: "/dst/file/attachment/manage?action=upload",
      method: "post",
      data: formData,
      headers: { "Content-Type": "multipart/form-data" },
      onUploadProgress: (progressEvent) => {
        if (progressEvent.total) {
          const percent = Math.round((progressEvent.loaded * 100) / progressEvent.total);
          onProgress?.(percent);
        }
      },
    });
  },

  /** 上传文件（传入 File） */
  uploadFile(file: File) {
    const formData = new FormData();
    formData.append("file", file);
    return request<any, FileInfo>({
      url: "/dst/file/attachment/manage?action=upload",
      method: "post",
      data: formData,
      headers: { "Content-Type": "multipart/form-data" },
    });
  },

  /** 上传文件（传入 base64 字符串） */
  async uploadBase64(base64: string, fileName: string, mimeType: string) {
    const response = await fetch(base64);
    const blob = await response.blob();
    const file = new File([blob], fileName, { type: mimeType });
    const formData = new FormData();
    formData.append("file", file);
    return request<any, FileInfo>({
      url: "/dst/file/attachment/manage?action=upload",
      method: "post",
      data: formData,
      headers: { "Content-Type": "multipart/form-data" },
    });
  },

  /** 删除文件 */
  delete(tid?: string) {
    return request({
      url: "/dst/file/attachment/manage?action=delete&tid=" + tid,
      method: "post",
      headers: { "Content-Type": "multipart/form-data" },
    });
  },

  /** 从文件记录读取下载参数，并请求已登记的 Magic 接口。 */
  download(file: Pick<FileInfo, "name" | "tid"> & { url?: string }) {
    const { name, tid, url } = file;
    const fileUrl = url && new URL(url, window.location.origin);
    const platformFile = fileUrl && fileUrl.origin === window.location.origin &&
      (fileUrl.pathname === "/dst/file/attachment/download" || fileUrl.pathname === "/data/download");
    // 历史附件可能只保存链接。读取其中的文件 ID，下载统一使用正式入口。
    const fileId = platformFile ? fileUrl.searchParams.get("fileId") || tid : !url ? tid : undefined;
    if (!fileId && (!url || platformFile)) return;
    return request({
      url: fileId ? "/dst/file/attachment/download" : url,
      params: fileId ? { fileId } : undefined,
      method: "get",
      responseType: "blob",
    }).then((res) => {
      const blob = new Blob([res.data]);
      const a = document.createElement("a");
      const urlObject = window.URL.createObjectURL(blob);
      a.href = urlObject;
      a.download = name || "下载文件";
      a.click();
      window.URL.revokeObjectURL(urlObject);
    });
  },
};

export default FileAPI;

export interface FileInfo {
  name: string;
  url: string;
  tid?: string;
}
