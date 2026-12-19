import React, { useEffect, useState, useCallback } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import {
  Download,
  Upload,
  FolderOpen,
  RefreshCw,
  Image as ImageIcon,
  Film,
  X,
  CheckCircle2,
  AlertTriangle,
  WifiOff,
  ShieldAlert,
  ArrowUp,
  ArrowDown,
} from "lucide-react";
import type {
  GalleryDoneEvent,
  GalleryErrorEvent,
  GalleryItem,
  GalleryKind,
  GalleryListEvent,
  GalleryProgressEvent,
} from "../types";

interface TransferItem {
  transfer_id: string;
  direction: "download" | "upload";
  name: string;
  media_id?: string;
  received_bytes: number;
  total_bytes: number | null;
  percent: number;
  status: "active" | "done" | "error";
  message?: string;
}

interface GalleryTabProps {
  connected: boolean;
  deviceName: string | null;
}

const PAGE_LIMIT = 36;

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function formatDate(ms: number): string {
  if (!ms) return "—";
  try {
    return new Date(ms).toLocaleDateString("pt-BR", {
      day: "2-digit",
      month: "2-digit",
      year: "numeric",
    });
  } catch {
    return "—";
  }
}

function formatDuration(ms: number | null): string | null {
  if (ms == null || ms <= 0) return null;
  const totalSecs = Math.floor(ms / 1000);
  const mins = Math.floor(totalSecs / 60);
  const secs = totalSecs % 60;
  return `${mins}:${secs.toString().padStart(2, "0")}`;
}

export default function GalleryTab({ connected, deviceName }: GalleryTabProps) {
  const [kind, setKind] = useState<GalleryKind>("all");
  const [items, setItems] = useState<GalleryItem[]>([]);
  const [total, setTotal] = useState<number>(0);
  const [loading, setLoading] = useState<boolean>(false);
  const [listError, setListError] = useState<string | null>(null);
  const [isDragging, setIsDragging] = useState<boolean>(false);
  const [transfers, setTransfers] = useState<Record<string, TransferItem>>({});
  const [mediaToTransfer, setMediaToTransfer] = useState<Record<string, string>>({});

  const fetchPage = useCallback(
    async (offset: number, targetKind: GalleryKind) => {
      if (!connected) return;
      setLoading(true);
      if (offset === 0) {
        setListError(null);
      }
      try {
        await invoke("gallery_list", {
          offset,
          limit: PAGE_LIMIT,
          kind: targetKind,
        });
      } catch (err) {
        setLoading(false);
        setListError(String(err));
      }
    },
    [connected]
  );

  // Auto-load gallery when connected or filter changes
  useEffect(() => {
    if (!connected) {
      setItems([]);
      setTotal(0);
      setListError(null);
      setLoading(false);
      return;
    }
    fetchPage(0, kind);
  }, [connected, kind, fetchPage]);

  // Listen to backend Tauri gallery events
  useEffect(() => {
    const unlisteners: Array<() => void> = [];

    const setup = async () => {
      unlisteners.push(
        await listen<GalleryListEvent>("gallery-list", (ev) => {
          const payload = ev.payload;
          setLoading(false);
          setListError(null);
          setTotal(payload.total);
          setItems((prev) =>
            payload.offset === 0 ? payload.items : [...prev, ...payload.items]
          );
        })
      );

      unlisteners.push(
        await listen<GalleryProgressEvent>("gallery-progress", (ev) => {
          const p = ev.payload;
          setTransfers((prev) => {
            const existing = prev[p.transfer_id];
            return {
              ...prev,
              [p.transfer_id]: {
                transfer_id: p.transfer_id,
                direction: p.direction,
                name: p.name || existing?.name || "Arquivo",
                media_id: existing?.media_id,
                received_bytes: p.received_bytes,
                total_bytes: p.total_bytes,
                percent: p.percent,
                status: "active",
              },
            };
          });
        })
      );

      unlisteners.push(
        await listen<GalleryDoneEvent>("gallery-done", (ev) => {
          const d = ev.payload;
          setTransfers((prev) => {
            const existing = prev[d.transfer_id];
            return {
              ...prev,
              [d.transfer_id]: {
                transfer_id: d.transfer_id,
                direction: d.direction,
                name: d.name || existing?.name || "Arquivo",
                media_id: existing?.media_id,
                received_bytes: d.size_bytes,
                total_bytes: d.size_bytes,
                percent: 100,
                status: "done",
                message:
                  d.direction === "upload"
                    ? "Salvo no celular"
                    : "Salvo em Downloads/AI Sync",
              },
            };
          });
        })
      );

      unlisteners.push(
        await listen<GalleryErrorEvent>("gallery-error", (ev) => {
          const err = ev.payload;
          if (!err.transfer_id) {
            setLoading(false);
            setListError(err.message);
            return;
          }
          const tid = err.transfer_id;
          setTransfers((prev) => {
            const existing = prev[tid];
            return {
              ...prev,
              [tid]: {
                transfer_id: tid,
                direction: err.direction ?? existing?.direction ?? "download",
                name: err.name ?? existing?.name ?? "Arquivo",
                media_id: existing?.media_id,
                received_bytes: existing?.received_bytes ?? 0,
                total_bytes: existing?.total_bytes ?? null,
                percent: existing?.percent ?? 0,
                status: "error",
                message: err.message,
              },
            };
          });
        })
      );
    };

    setup();
    return () => {
      unlisteners.forEach((u) => u());
    };
  }, []);

  // Native Tauri v2 Drag & Drop support for sending files from PC to Android
  useEffect(() => {
    let unlisten: (() => void) | undefined;
    getCurrentWebview()
      .onDragDropEvent((event) => {
        if (!connected) return;
        if (event.payload.type === "enter" || event.payload.type === "over") {
          setIsDragging(true);
        } else if (event.payload.type === "leave") {
          setIsDragging(false);
        } else if (event.payload.type === "drop") {
          setIsDragging(false);
          const paths = event.payload.paths ?? [];
          paths.forEach((p) => {
            invoke<string>("gallery_upload", { path: p }).catch((err) => {
              setListError(`Erro ao enviar arquivo: ${err}`);
            });
          });
        }
      })
      .then((fn) => {
        unlisten = fn;
      })
      .catch(() => {});

    return () => {
      unlisten?.();
    };
  }, [connected]);

  const handleDownload = async (item: GalleryItem) => {
    try {
      const tid = await invoke<string>("gallery_download", { id: item.id });
      setMediaToTransfer((prev) => ({ ...prev, [item.id]: tid }));
      setTransfers((prev) => ({
        ...prev,
        [tid]: {
          transfer_id: tid,
          direction: "download",
          name: item.name,
          media_id: item.id,
          received_bytes: 0,
          total_bytes: item.size_bytes,
          percent: 0,
          status: "active",
        },
      }));
    } catch (err) {
      setListError(String(err));
    }
  };

  const handlePickAndUpload = async () => {
    try {
      const paths = await invoke<string[]>("gallery_pick_files");
      for (const path of paths) {
        await invoke<string>("gallery_upload", { path });
      }
    } catch (err) {
      setListError(String(err));
    }
  };

  const handleCancel = async (transferId: string) => {
    await invoke("gallery_cancel", { transferId }).catch(() => {});
  };

  const handleOpenFolder = async () => {
    await invoke("gallery_open_folder").catch((err) => setListError(String(err)));
  };

  const clearFinishedTransfers = () => {
    setTransfers((prev) => {
      const next: Record<string, TransferItem> = {};
      for (const [k, v] of Object.entries(prev)) {
        if (v.status === "active") next[k] = v;
      }
      return next;
    });
  };

  if (!connected) {
    return (
      <section className="card gallery-empty-state">
        <WifiOff size={36} color="#64748b" />
        <h3>Nenhum celular conectado</h3>
        <p>
          Conecte seu Android pareado no Wi-Fi para navegar pelas fotos e vídeos
          do celular ou enviar arquivos do PC com criptografia E2EE.
        </p>
      </section>
    );
  }

  const transferList = Object.values(transfers).reverse();
  const isPermissionError =
    listError != null &&
    (listError.toLowerCase().includes("permissão") ||
      listError.toLowerCase().includes("galeria"));

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 16 }}>
      {/* Upload Dropzone & Quick Actions */}
      <section
        className={`card upload-dropzone ${isDragging ? "dragging" : ""}`}
      >
        <div className="upload-dropzone-row">
          <div style={{ display: "flex", alignItems: "center", gap: 12 }}>
            <div className="brand-icon" style={{ width: 38, height: 38 }}>
              <Upload size={18} />
            </div>
            <div>
              <strong style={{ fontSize: 14 }}>
                Enviar arquivos para {deviceName ?? "o celular"}
              </strong>
              <p style={{ fontSize: 12, color: "var(--text-muted)" }}>
                Arraste e solte fotos, vídeos ou arquivos aqui, ou clique no
                botão ao lado.
              </p>
            </div>
          </div>

          <div style={{ display: "flex", gap: 8, flexWrap: "wrap" }}>
            <button className="btn btn-primary" onClick={handlePickAndUpload}>
              <Upload size={15} />
              Enviar arquivos para o celular
            </button>
            <button className="btn btn-secondary" onClick={handleOpenFolder}>
              <FolderOpen size={15} />
              Abrir pasta de downloads
            </button>
          </div>
        </div>
      </section>

      {/* Active & Recent Transfers List */}
      {transferList.length > 0 && (
        <section className="card" style={{ gap: 10 }}>
          <div className="card-header">
            <div className="card-title">Transferências ({transferList.length})</div>
            {transferList.some((t) => t.status !== "active") && (
              <button
                className="btn btn-secondary"
                style={{ padding: "5px 10px", fontSize: 12 }}
                onClick={clearFinishedTransfers}
              >
                Limpar concluídas
              </button>
            )}
          </div>
          <div className="transfer-list">
            {transferList.map((tx) => (
              <div className="transfer-row" key={tx.transfer_id}>
                <div className="transfer-top">
                  <div className="transfer-name">
                    <span
                      className={`dir-badge ${
                        tx.direction === "upload" ? "dir-up" : "dir-down"
                      }`}
                    >
                      {tx.direction === "upload" ? (
                        <>
                          <ArrowUp size={12} /> Enviando
                        </>
                      ) : (
                        <>
                          <ArrowDown size={12} /> Recebendo
                        </>
                      )}
                    </span>
                    <strong title={tx.name}>{tx.name}</strong>
                  </div>

                  <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
                    {tx.status === "active" && (
                      <>
                        <span className="mono" style={{ fontSize: 12, color: "var(--accent)" }}>
                          {tx.percent}% ({formatBytes(tx.received_bytes)}
                          {tx.total_bytes ? ` / ${formatBytes(tx.total_bytes)}` : ""})
                        </span>
                        <button
                          className="btn btn-danger"
                          style={{ padding: "4px 8px", fontSize: 11 }}
                          onClick={() => handleCancel(tx.transfer_id)}
                        >
                          <X size={13} />
                          Cancelar
                        </button>
                      </>
                    )}
                    {tx.status === "done" && (
                      <span className="pill pill-green" style={{ padding: "3px 9px" }}>
                        <CheckCircle2 size={13} />
                        {tx.message ?? "Concluído"}
                      </span>
                    )}
                    {tx.status === "error" && (
                      <span className="pill pill-amber" style={{ padding: "3px 9px" }}>
                        <AlertTriangle size={13} />
                        {tx.message ?? "Erro"}
                      </span>
                    )}
                  </div>
                </div>
                {tx.status === "active" && (
                  <div className="progress-track">
                    <div
                      className="progress-fill"
                      style={{ width: `${tx.percent}%` }}
                    />
                  </div>
                )}
              </div>
            ))}
          </div>
        </section>
      )}

      {/* Gallery Filter Toolbar & Grid */}
      <section className="card">
        <div className="card-header" style={{ flexWrap: "wrap" }}>
          <div className="filter-pills">
            {(
              [
                { id: "all", label: "Todos" },
                { id: "image", label: "Fotos" },
                { id: "video", label: "Vídeos" },
              ] as const
            ).map((f) => (
              <button
                key={f.id}
                className={`filter-pill ${kind === f.id ? "active" : ""}`}
                onClick={() => setKind(f.id)}
              >
                {f.label}
              </button>
            ))}
          </div>

          <div style={{ display: "flex", alignItems: "center", gap: 10 }}>
            <span className="stat-label">
              {total > 0 ? `${items.length} de ${total} itens` : "Galeria do celular"}
            </span>
            <button
              className="btn btn-secondary"
              style={{ padding: "6px 11px" }}
              onClick={() => fetchPage(0, kind)}
              disabled={loading}
            >
              <RefreshCw size={14} />
              Atualizar
            </button>
          </div>
        </div>

        {/* Permission / Error Empty State */}
        {listError && (
          <div className="gallery-empty-state" style={{ padding: 28 }}>
            <ShieldAlert size={34} color="#f59e0b" />
            <h3>
              {isPermissionError
                ? "Aguardando permissão no celular"
                : "Não foi possível carregar a galeria"}
            </h3>
            <p>{listError}</p>
            <button
              className="btn btn-primary"
              onClick={() => fetchPage(0, kind)}
            >
              <RefreshCw size={14} />
              Tentar novamente
            </button>
          </div>
        )}

        {/* Loading initial state */}
        {!listError && loading && items.length === 0 && (
          <div className="gallery-empty-state" style={{ padding: 32 }}>
            <p>Carregando miniaturas criptografadas do celular...</p>
          </div>
        )}

        {/* Empty Items State */}
        {!listError && !loading && items.length === 0 && (
          <div className="gallery-empty-state" style={{ padding: 32 }}>
            <ImageIcon size={34} color="#64748b" />
            <h3>Nenhum item encontrado</h3>
            <p>
              Não há fotos ou vídeos disponíveis para o filtro selecionado no
              celular.
            </p>
          </div>
        )}

        {/* Thumbnail Grid */}
        {items.length > 0 && (
          <>
            <div className="gallery-grid">
              {items.map((item) => {
                const isVideo = item.mime.startsWith("video/");
                const dur = formatDuration(item.duration_ms);
                const activeTid = mediaToTransfer[item.id];
                const tx = activeTid ? transfers[activeTid] : undefined;
                const isDownloading = tx?.status === "active";

                return (
                  <div className="gallery-card" key={item.id}>
                    <div className="gallery-thumb-box">
                      {item.thumb_b64 ? (
                        <img
                          src={`data:image/jpeg;base64,${item.thumb_b64}`}
                          alt={item.name}
                          loading="lazy"
                        />
                      ) : (
                        <div className="gallery-thumb-fallback">
                          {isVideo ? <Film size={28} /> : <ImageIcon size={28} />}
                        </div>
                      )}
                      {isVideo && (
                        <span className="video-badge">
                          <Film size={11} />
                          {dur ?? "Vídeo"}
                        </span>
                      )}
                    </div>

                    <div className="gallery-meta">
                      <strong title={item.name}>{item.name}</strong>
                      <span>
                        {formatBytes(item.size_bytes)} • {formatDate(item.date_added_ms)}
                      </span>
                    </div>

                    {isDownloading && tx ? (
                      <div style={{ display: "flex", flexDirection: "column", gap: 6 }}>
                        <div className="progress-track">
                          <div
                            className="progress-fill"
                            style={{ width: `${tx.percent}%` }}
                          />
                        </div>
                        <button
                          className="btn btn-danger"
                          style={{ padding: "5px 8px", fontSize: 11, width: "100%" }}
                          onClick={() => handleCancel(tx.transfer_id)}
                        >
                          <X size={12} />
                          Cancelar ({tx.percent}%)
                        </button>
                      </div>
                    ) : (
                      <button
                        className="btn btn-secondary"
                        style={{ padding: "6px 10px", fontSize: 12, width: "100%" }}
                        onClick={() => handleDownload(item)}
                      >
                        <Download size={13} />
                        {tx?.status === "done" ? "Baixar novamente" : "Baixar"}
                      </button>
                    )}
                  </div>
                );
              })}
            </div>

            {items.length < total && (
              <div style={{ display: "flex", justifyContent: "center", paddingTop: 6 }}>
                <button
                  className="btn btn-secondary"
                  onClick={() => fetchPage(items.length, kind)}
                  disabled={loading}
                >
                  {loading ? "Carregando..." : "Carregar mais"}
                </button>
              </div>
            )}
          </>
        )}
      </section>
    </div>
  );
}
