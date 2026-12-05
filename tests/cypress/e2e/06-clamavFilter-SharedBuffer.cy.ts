/**
 * Multipart uploads through the filter, end to end against the live daemon.
 *
 * - An ordinary file passes on to the application, and the EICAR test file answers 403.
 * - An upload larger than the 100 MiB scan limit answers 413, whether its length is declared or it
 *   is streamed without one.
 * - Uploads in progress share one buffer total, `max_buffered_bytes`, which assets/provisioning.yml
 *   sets to its minimum (100 MiB). An upload that does not fit beside the uploads in progress
 *   answers 503, and the next upload is served once they end.
 *
 * The uploads are sent from Node by the tasks of plugins/uploads.js: they control the declared
 * Content-Length and can keep an upload open, which cy.request cannot do.
 */
describe('ClamAV Filter — multipart uploads and the shared upload buffer', () => {
    // Any URL works: the filter is global and runs before the application handler, which answers
    // 404 here.
    const targetUrl = `${Cypress.config('baseUrl')}/modules/clamav-filter/upload-target`
    const MIB = 1024 * 1024
    const SCAN_LIMIT = 100 * MIB
    const FILTER_ANSWERS = [403, 413, 500, 503]
    const cleanText = 'This is a clean test file with no threats.'
    // Raw EICAR bytes: the standard antivirus test file
    const eicar = 'X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*'

    type Status = number | string

    interface Answer {
        status: Status
    }

    interface HeldUpload {
        id: number
        status: Status | null
    }

    const postFile = (content: string, attempts = 1) =>
        cy.task<Answer>('postMultipartFile', { url: targetUrl, fileName: 'upload.txt', content, attempts })

    const expectPassedOn = (answer: Answer) => {
        expect(answer.status, 'the upload reaches the application').to.be.a('number')
        expect(answer.status, 'the upload reaches the application').not.to.be.oneOf(FILTER_ANSWERS)
    }

    let heldId: number | null = null

    const startHeldUpload = (declaredBytes: number) =>
        cy.task<HeldUpload>('startHeldUpload', { url: targetUrl, declaredBytes }).then((held) => {
            heldId = held.id
            expect(held.status, 'the first upload is still in progress').to.be.null
        })

    const releaseHeldUpload = () => {
        if (heldId !== null) {
            cy.task('releaseHeldUpload', { id: heldId })
            heldId = null
        }
    }

    afterEach(releaseHeldUpload)

    describe('Scanning', () => {
        it('passes an ordinary multipart file on to the application', () => {
            postFile(cleanText).then(expectPassedOn)
        })

        it('answers 403 to a multipart upload of the EICAR test file', () => {
            postFile(eicar).its('status').should('eq', 403)
        })
    })

    describe('Size limit', () => {
        it('answers 413 to a multipart upload that declares a length above the scan limit', () => {
            cy.task<Answer>('postDeclaredLength', { url: targetUrl, declaredBytes: SCAN_LIMIT + MIB })
                .its('status')
                .should('eq', 413)
        })

        it('answers 413 to a multipart upload streamed past the scan limit, then serves the next upload', () => {
            cy.task<Answer>(
                'postStreamedMultipart',
                { url: targetUrl, totalBytes: SCAN_LIMIT + MIB, timeoutMs: 150000 },
                { timeout: 180000 },
            )
                .its('status')
                .should('eq', 413)
            postFile(cleanText, 10).then(expectPassedOn)
        })
    })

    describe('Shared upload buffer', () => {
        it('serves an upload that fits beside an upload in progress', () => {
            startHeldUpload(70 * MIB)
            postFile(cleanText).then(expectPassedOn)
        })

        it('answers 503 to an upload that does not fit beside an upload in progress, then serves the next one', () => {
            startHeldUpload(70 * MIB)
            cy.task<Answer>('postDeclaredLength', { url: targetUrl, declaredBytes: 40 * MIB })
                .its('status')
                .should('eq', 503)
            cy.then(releaseHeldUpload)
            // The first upload gives its share back when its request ends on the server side
            postFile(cleanText, 10).then(expectPassedOn)
        })
    })
})
