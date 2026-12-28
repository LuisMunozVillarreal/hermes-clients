export const expired = item => Boolean(item.at && item.at * 1000 <= Date.now());

// Only drafts, voice preferences and unacknowledged deliveries live here.
// Never persist the client, request headers, server errors or chat history.
export async function openOutbox(identity) {
  if (!identity || typeof identity !== 'string') throw new Error('Missing outbox identity');
  const db = await new Promise((resolve, reject) => {
    const open = indexedDB.open(`bridge-outbox:${identity}`, 1);
    open.onupgradeneeded = () => {
      open.result.createObjectStore('drafts');
      open.result.createObjectStore('pending', { keyPath: 'id', autoIncrement: true });
    };
    open.onerror = () => reject(open.error);
    open.onsuccess = () => resolve(open.result);
  });

  function transact(names, mode, operation) {
    return new Promise((resolve, reject) => {
      const tx = db.transaction(names, mode, { durability: 'strict' });
      tx.onabort = () => reject(tx.error);
      try {
        const request = operation(...names.map(name => tx.objectStore(name)));
        tx.oncomplete = () => resolve(request?.result);
      } catch (error) {
        tx.abort();
        reject(error);
      }
    });
  }

  const key = session => session === null ? [] : [session];
  const list = () => transact(['pending'], 'readonly', pending => pending.getAll());
  // Compare and replace inside one transaction, including across open tabs.
  async function replace(old, next) {
    let changed = false;
    await transact(['pending'], 'readwrite', pending => {
      const request = pending.get(old.id);
      request.onsuccess = () => {
        const current = request.result;
        if (current?.requestId !== old.requestId || current.status !== old.status) return;
        if (next) pending.put(next);
        else pending.delete(old.id);
        changed = true;
      };
    });
    return changed;
  }

  let closed = false;
  let work = Promise.resolve();
  const online = ctx => !closed && ctx.state.online;
  async function drain(ctx, update, delivered) {
    const blocked = new Set();
    for (let item of await list()) {
      if (!online(ctx)) break;
      if (blocked.has(item.session)) continue;
      blocked.add(item.session);
      if (item.status !== 'queued') continue;
      async function mark(status) {
        const next = { ...item, status };
        if (!await replace(item, next)) return false;
        item = next;
        await update(item.id);
        return true;
      }
      if (expired(item)) {
        await mark('expired');
        continue;
      }
      if (!await mark('uploading')) continue;
      let receipt;
      try {
        for (const attachment of item.files) {
          if (attachment.id) continue;
          if (!online(ctx)) break;
          const ref = await ctx.api.upload(attachment.file, attachment.voice);
          if (!ref?.id) throw new Error('Upload failed');
          attachment.id = ref.id;
          if (!await replace(item, item)) break;
        }
        if (!online(ctx)) {
          await mark('queued');
          break;
        }
        // Commit before contacting the server. A crash here requires review,
        // never an automatic repeat of a possibly accepted request.
        if (!await mark('sending')) continue;
        if (!online(ctx)) {
          await mark('queued');
          break;
        }
        if (expired(item)) {
          await mark('expired');
          continue;
        }
        const { requestId, session, text, mode, replyTo, at } = item;
        receipt = await ctx.send({ requestId, session, text, mode,
          files: item.files.map(file => file.id), ...(replyTo && { replyTo }), ...(at && { at }) });
        if (!['accepted', 'completed', 'queued', 'scheduled'].includes(receipt?.status)) {
          await mark('uncertain');
          continue;
        }
      } catch (error) {
        if (item.status === 'sending' && error?.uncertain) await mark('uncertain');
        else if (error?.offline) {
          await mark('queued');
          break;
        } else await mark('failed');
        continue;
      }
      // A refresh or host notification failure must not roll back acceptance.
      await replace(item, null);
      blocked.delete(item.session);
      await delivered(receipt, item);
    }
    if (!closed) await update(null);
  }
  return {
    list,
    close() {
      closed = true;
      work.then(() => db.close());
    },
    enqueue(session, draft, mode, at, clear = true) {
      const { text, files, replyTo } = draft;
      return transact(['drafts', 'pending'], 'readwrite', (drafts, pending) => {
        if (clear) drafts.delete(key(session));
        return pending.add({ requestId: crypto.randomUUID(), session, text, files,
          replyTo, mode, at, status: 'queued' });
      });
    },
    resolve(item, action) {
      return replace(item, action === 'retry' ? {
        ...item, at: expired(item) ? undefined : item.at, status: 'queued', requestId: crypto.randomUUID(),
      } : null);
    },
    flush(ctx, update = () => {}, delivered = () => {}) {
      const result = work.then(() => drain(ctx, update, delivered));
      work = result.catch(() => {});
      return result;
    },
    silence: () => transact(['drafts'], 'readonly', drafts => drafts.get('silence')),
    setSilence: seconds => transact(['drafts'], 'readwrite', drafts => drafts.put(seconds, 'silence')),
    load: session => transact(['drafts'], 'readonly', drafts => drafts.get(key(session))),
    save: (session, draft) => transact(['drafts'], 'readwrite', drafts =>
      draft ? drafts.put(draft, key(session)) : drafts.delete(key(session))),
  };
}
