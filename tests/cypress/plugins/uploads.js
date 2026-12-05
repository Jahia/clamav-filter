/**
 * Cypress tasks that send multipart uploads from Node, where the test controls the declared
 * Content-Length, the streaming of the body and how long a request stays open. cy.request always
 * sends a complete body at once, so it cannot hold an upload in progress or stream one.
 *
 * Every task resolves with the HTTP status of the answer, the string 'timeout' when no answer came
 * in time, or 'error: <code>' when the connection failed before an answer.
 *
 * The writes and the retries are sequential on purpose, so they await inside their loops.
 */
/* eslint-disable no-await-in-loop */
/* eslint-disable @typescript-eslint/no-var-requires */
const http = require('http')
const https = require('https')
/* eslint-enable @typescript-eslint/no-var-requires */

const BOUNDARY = '----clamav-filter-cypress-boundary'
const CHUNK = Buffer.alloc(1024 * 1024, 0x61)
const FIRST_BYTES = 64 * 1024

const heldUploads = new Map()
let nextHeldId = 1

const partHead = (fileName) =>
    Buffer.from(
        `--${BOUNDARY}\r\n` +
            `Content-Disposition: form-data; name="file"; filename="${fileName}"\r\n` +
            'Content-Type: application/octet-stream\r\n\r\n',
    )
const PART_TAIL = Buffer.from(`\r\n--${BOUNDARY}--\r\n`)

const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

/** Opens a multipart POST. `answered` resolves with the status, or with 'error: ...'. */
const openUpload = (url, headers) => {
    const lib = url.startsWith('https:') ? https : http
    const req = lib.request(url, {
        method: 'POST',
        headers: { 'Content-Type': `multipart/form-data; boundary=${BOUNDARY}`, ...headers },
    })
    const upload = { req, status: null }
    upload.answered = new Promise((resolve) => {
        req.on('response', (res) => {
            res.resume()
            upload.status = res.statusCode
            resolve(res.statusCode)
        })
        req.on('error', (err) => {
            const failure = `error: ${err.code || err.message}`
            if (upload.status === null) {
                upload.status = failure
            }

            resolve(upload.status)
        })
    })
    return upload
}

const withTimeout = (promise, ms) => {
    let timer
    const timeout = new Promise((resolve) => {
        timer = setTimeout(() => resolve('timeout'), ms)
    })
    return Promise.race([promise, timeout]).finally(() => clearTimeout(timer))
}

/** Writes `total` filler bytes, honouring back-pressure, and stops early once an answer came. */
const writeFiller = async (upload, total) => {
    let sent = 0
    while (sent < total && upload.status === null) {
        const size = Math.min(CHUNK.length, total - sent)
        const flushed = upload.req.write(size === CHUNK.length ? CHUNK : CHUNK.subarray(0, size))
        sent += size
        if (!flushed) {
            await new Promise((resolve) => {
                const resume = () => {
                    upload.req.off('drain', resume)
                    upload.req.off('close', resume)
                    resolve()
                }

                upload.req.once('drain', resume)
                upload.req.once('close', resume)
            })
        }
    }
}

module.exports = {
    /**
     * Posts one small file as a complete multipart body of declared length. With `attempts` above 1
     * the post is repeated, `retryDelayMs` apart, while the answer is 503.
     */
    postMultipartFile: async ({ url, fileName, content, attempts = 1, retryDelayMs = 1000, timeoutMs = 30000 }) => {
        const body = Buffer.concat([partHead(fileName), Buffer.from(content, 'utf8'), PART_TAIL])
        let status
        let attempt = 0
        do {
            if (attempt > 0) {
                await delay(retryDelayMs)
            }

            attempt += 1
            const upload = openUpload(url, { 'Content-Length': body.length })
            upload.req.end(body)
            status = await withTimeout(upload.answered, timeoutMs)
            upload.req.destroy()
        } while (status === 503 && attempt < attempts)

        return { status, attempts: attempt }
    },

    /**
     * Starts a multipart upload that declares `declaredBytes`, sends its first bytes and keeps the
     * request open until releaseHeldUpload. Resolves after `settleMs` with the upload id, and with
     * the status if the server already answered (null while the upload is still in progress).
     */
    startHeldUpload: async ({ url, declaredBytes, settleMs = 3000 }) => {
        const upload = openUpload(url, { 'Content-Length': declaredBytes })
        upload.req.write(partHead('held-upload.bin'))
        upload.req.write(CHUNK.subarray(0, FIRST_BYTES))
        const id = nextHeldId
        nextHeldId += 1
        heldUploads.set(id, upload)
        await delay(settleMs)
        return { id, status: upload.status }
    },

    /** Closes a held upload without completing its body. */
    releaseHeldUpload: async ({ id }) => {
        const upload = heldUploads.get(id)
        if (upload) {
            upload.req.destroy()
            heldUploads.delete(id)
        }

        return true
    },

    /**
     * Sends the headers of a multipart upload that declares `declaredBytes`, without its body, and
     * waits for the answer.
     */
    postDeclaredLength: async ({ url, declaredBytes, timeoutMs = 15000 }) => {
        const upload = openUpload(url, { 'Content-Length': declaredBytes })
        upload.req.flushHeaders()
        const status = await withTimeout(upload.answered, timeoutMs)
        upload.req.destroy()
        return { status }
    },

    /**
     * Streams a multipart upload of `totalBytes` with chunked transfer encoding, so the server only
     * learns its size while reading it.
     */
    postStreamedMultipart: async ({ url, totalBytes, timeoutMs = 120000 }) => {
        const upload = openUpload(url, { 'Transfer-Encoding': 'chunked' })
        upload.req.write(partHead('streamed-upload.bin'))
        await writeFiller(upload, totalBytes)
        if (upload.status === null) {
            upload.req.end(PART_TAIL)
        }

        const status = await withTimeout(upload.answered, timeoutMs)
        upload.req.destroy()
        return { status }
    },
}
