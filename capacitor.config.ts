import type { CapacitorConfig } from '@capacitor/cli';

const config: CapacitorConfig = {
  appId: 'in.quantrinity.quanty',
  appName: 'Quanty',
  webDir: 'www',
  backgroundColor: '#070812',
  loggingBehavior: 'debug',
  server: {
    url: 'https://quanty.quantrinity.in',
    hostname: 'quanty.quantrinity.in',
    androidScheme: 'https',
    cleartext: false,
    allowNavigation: [
      'quanty.quantrinity.in',
      '*.quantrinity.in',
      'id.quantmail.in',
      '*.quantmail.in',
    ],
    errorPath: 'error.html',
  },
  android: {
    backgroundColor: '#070812',
    allowMixedContent: false,
  },
  ios: {
    backgroundColor: '#070812',
    contentInset: 'automatic',
  },
};

export default config;
