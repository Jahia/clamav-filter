import React from 'react';
import PropTypes from 'prop-types';
import {useTranslation} from 'react-i18next';
import {Button, Paper, Typography} from '@jahia/moonstone';
import styles from './ClamavFilter.module.scss';

const PingSection = ({pingStatus, isPinging, onPing}) => {
    const {t} = useTranslation('clamav-filter');
    return (
        <Paper className={`${styles.cf_card} ${styles.cf_pingSection}`}>
            <h2 className={styles.cf_sectionTitle}>{t('label.connectionTestTitle')}</h2>
            <Typography>{t('label.pingDescription')}</Typography>
            {pingStatus === 'success' && (
                <div aria-hidden="true" className={`${styles.cf_alert} ${styles['cf_alert--success']}`}>
                    <span aria-hidden="true" className={styles.cf_alertIcon}>✓</span> {t('label.pingSuccess')}
                </div>
            )}
            {pingStatus === 'error' && (
                <div aria-hidden="true" className={`${styles.cf_alert} ${styles['cf_alert--error']}`}>
                    <span aria-hidden="true" className={styles.cf_alertIcon}>✕</span> {t('label.pingError')}
                </div>
            )}
            <Button
                type="button"
                size="big"
                className={styles.cf_target}
                label={isPinging ? t('label.testing') : t('label.testConnection')}
                isDisabled={isPinging}
                aria-busy={isPinging}
                onClick={onPing}
            />
        </Paper>
    );
};

PingSection.propTypes = {
    pingStatus: PropTypes.oneOf(['success', 'error']),
    isPinging: PropTypes.bool,
    onPing: PropTypes.func.isRequired
};

export default PingSection;
