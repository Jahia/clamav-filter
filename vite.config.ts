import {defineConfig} from 'vite';
import jahiaFederationPlugin from '@jahia/vite-federation-plugin';
import sbom from 'rollup-plugin-sbom';

// Vitest reuses this file. The federation plugin rewrites shared imports for the
// app-shell runtime, so it is left out when Vitest runs the unit tests.
const isVitest = Boolean(process.env.VITEST);

export default defineConfig({
    build: {
        outDir: 'src/main/resources/javascript/apps'
    },
    plugins: isVitest ? [] : [
        jahiaFederationPlugin({
            exposes: {
                './init': './src/javascript/init.js'
            }
        }),
        sbom({
            specVersion: '1.4',
            rootComponentType: 'library',
            outDir: 'bom'
        })
    ],
    test: {
        environment: 'jsdom',
        globals: true,
        setupFiles: ['./vitest.setup.js'],
        include: ['src/javascript/**/*.test.{js,jsx}'],
        coverage: {
            include: ['src/javascript/ClamavFilter/**/*.{js,jsx}']
        }
    }
});
