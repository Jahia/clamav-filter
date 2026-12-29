import {vi} from 'vitest';
import React from 'react';
import {render, screen, fireEvent} from '@testing-library/react';
import PingSection from './PingSection';

vi.mock('react-i18next', () => ({
    useTranslation: () => ({t: key => key})
}));

vi.mock('@jahia/moonstone', async () => {
    const React = await import('react');
    return {
        Button: ({label, isDisabled, size, variant, ...props}) => React.createElement('button', {type: 'button', disabled: isDisabled, 'data-size': size, 'data-variant': variant, ...props}, label),
        Paper: ({children, ...props}) => React.createElement('section', props, children),
        Typography: ({children}) => React.createElement('span', null, children)
    };
});

describe('PingSection', () => {
    test('renders the test-connection button when idle', () => {
        render(<PingSection pingStatus={null} isPinging={false} onPing={vi.fn()}/>);
        expect(screen.getByText('label.testConnection')).toBeInTheDocument();
    });

    test('shows the testing label and disables the button while pinging', () => {
        render(<PingSection isPinging pingStatus={null} onPing={vi.fn()}/>);
        const btn = screen.getByText('label.testing');
        expect(btn).toBeDisabled();
        expect(btn).toHaveAttribute('aria-busy', 'true');
    });

    test('shows the success alert when ping succeeded', () => {
        render(<PingSection pingStatus="success" isPinging={false} onPing={vi.fn()}/>);
        expect(screen.getByText('label.pingSuccess')).toBeInTheDocument();
    });

    test('shows the error alert when ping failed', () => {
        render(<PingSection pingStatus="error" isPinging={false} onPing={vi.fn()}/>);
        expect(screen.getByText('label.pingError')).toBeInTheDocument();
    });

    test('calls onPing when the button is clicked', () => {
        const onPing = vi.fn();
        render(<PingSection pingStatus={null} isPinging={false} onPing={onPing}/>);
        fireEvent.click(screen.getByText('label.testConnection'));
        expect(onPing).toHaveBeenCalledTimes(1);
    });
});
